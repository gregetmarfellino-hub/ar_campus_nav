package com.example.ar_campus_nav

import com.google.ar.core.Pose
import io.flutter.plugin.common.MethodChannel

/** A search owns no route. Only a verified scene ID can request one. */
internal class FindMe(raw: List<Map<String, Any?>>, private val channel: MethodChannel) {
    data class Place(val id: String, val label: String, val floor: Int, val model: EntranceScene.Model)
    val places = raw.map {
        Place(it["id"] as String, it["label"] as String, it["floor"] as Int,
            EntranceScene.Model.decode(it["scene"] as ByteArray))
    }
    init {
        require(places.isNotEmpty() && places.distinctBy { it.id }.size == places.size)
    }
    fun scanner() = EntranceScanner(candidates = places.map { it.model })

    // Guide images are optional UI. Transfer one at a time and never feed
    // a suggested photo or a virtual QR into geometric recognition.
    val guide = raw.indexOfFirst { it["guide"] == true }
    var displayed = -1
    fun image(place: Place, method: String, show: (ByteArray) -> Unit) {
        channel.invokeMethod(method, mapOf("id" to place.id), object : MethodChannel.Result {
            override fun success(result: Any?) {
                if (result is ByteArray && result.size in 1..700_000) show(result)
            }
            override fun error(code: String, message: String?, details: Any?) {}
            override fun notImplemented() {}
        })
    }

    data class Answer(
        val message: String? = null,
        val arrived: Boolean = false,
        val points: List<ArCoreTrackingEngine.RoutePoint> = emptyList(),
        val scenes: List<RouteScene> = emptyList(),
    )

    // A delayed reply belongs only to its original scanner and AR frame.
    class Request(
        val scanner: EntranceScanner,
        val place: Place,
        val sample: EntranceScanner.Result,
        val marker: Pose,
    ) {
        @Volatile var answer: Answer? = null
    }

    fun resolve(request: Request) {
        val place = request.place
        val local = request.marker.inverse().transformPoint(request.sample.camera.translation)
        channel.invokeMethod("route", mapOf(
            "id" to place.id, "right" to local[0].toDouble(), "up" to local[1].toDouble(),
            "forward" to -local[2].toDouble(),
        ), object : MethodChannel.Result {
            override fun success(result: Any?) {
                request.answer = try {
                    decode(place, result as Map<*, *>)
                } catch (_: Exception) {
                    Answer(message = "Could not verify this route. Choose a different destination.")
                }
            }
            override fun error(code: String, message: String?, details: Any?) {
                request.answer = Answer(message = "Route unavailable. Check the selected walk.")
            }
            override fun notImplemented() = error("missing", null, null)
        })
    }

    @Suppress("UNCHECKED_CAST")
    private fun decode(place: Place, data: Map<*, *>): Answer {
        (data["message"] as? String)?.let { return Answer(message = it) }
        if (data["arrived"] == true) return Answer(arrived = true)
        require(data["id"] == place.id)
        val rawPoints = data["points"] as List<Map<String, Any?>>
        val points = rawPoints.map { ArCoreTrackingEngine.RoutePoint.decode(it, true) }
        require(points.size >= 2 && points.first().floor == place.floor)
        require(points.all { it.checkpointRelativeUp?.isFinite() == true })
        if (points.any { it.floor != place.floor }) {
            require(points.maxOf { it.upMeters } - points.minOf { it.upMeters } >= .60f)
        }
        val scenes = (data["scenes"] as List<Map<String, Any?>>).map {
            RouteScene.decode(it, points.size)
        }
        val start = scenes.first()
        require(start.index == 0 && start.model.encode().contentEquals(place.model.encode()))
        return Answer(points = points, scenes = scenes)
    }
}
