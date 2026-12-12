package com.example.ar_campus_nav

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.ar.core.Pose
import kotlin.math.cos
import kotlin.math.sin

/** A saved scene on this route. Its marker is independent of the walkable node. */
internal class RouteScene(
    val index: Int,
    val label: String,
    val model: EntranceScene.Model,
    val photo: ByteArray,
    val startFromMarker: Pose,
) {
    fun preview(): Bitmap? = BitmapFactory.decodeByteArray(photo, 0, photo.size)

    companion object {
        fun decode(raw: Map<String, Any?>, routeSize: Int): RouteScene {
            fun number(key: String) = (raw[key] as Number).toFloat().also { require(it.isFinite()) }
            val index = (raw["index"] as Int).also { require(it in 0 until routeSize) }
            val png = raw["preview"] as ByteArray
            require(png.size in 1..700_000)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
            require(bounds.outMimeType == "image/png" && bounds.outWidth in 1..640 &&
                bounds.outHeight in 1..640)
            val angle = -Math.toRadians(number("facing").toDouble()).toFloat() / 2f
            val pose = Pose(
                floatArrayOf(number("right"), number("up"), -number("forward")),
                floatArrayOf(0f, sin(angle), 0f, cos(angle)),
            )
            return RouteScene(index, raw["label"] as String,
                EntranceScene.Model.decode(raw["scene"] as ByteArray), png, pose)
        }
    }
}
