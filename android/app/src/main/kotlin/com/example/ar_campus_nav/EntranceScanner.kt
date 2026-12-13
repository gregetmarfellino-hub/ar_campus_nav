package com.example.ar_campus_nav

import android.graphics.Bitmap
import android.graphics.Color
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.exceptions.NotYetAvailableException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.opencv.android.OpenCVLoader

/**
 * One capture or recognition attempt. Only camera copying runs on the GL
 * thread. Discard the scanner on tracking loss so that old results cannot
 * be used in a different AR frame. Keep at most one sample in flight.
 */
internal class EntranceScanner(
    val model: EntranceScene.Model? = null,
    private val candidates: List<EntranceScene.Model> = emptyList(),
) {
    fun fresh() = EntranceScanner(model, candidates)
    val finding get() = candidates.isNotEmpty()

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
        private val vision by lazy {
            check(OpenCVLoader.initLocal()) { "Cannot load offline recognition" }
            EntranceScene()
        }
    }

    data class Result(
        val time: Long,
        val camera: Pose,
        val hint: String,
        val count: Int = 0,
        val marker: DoubleArray? = null,
        val bytes: ByteArray? = null,
        val preview: ByteArray? = null,
        val candidate: Int = -1,
        val ambiguous: Boolean = false,
        val checked: Int = 0,
    )

    private val search by lazy { vision.Search(candidates) }
    private val builder by lazy { vision.Builder() }
    private val reader by lazy { vision.Reader(requireNotNull(model)) }
    private var pending: Future<Result>? = null
    private var last = 0L

    fun poll(frame: Frame, aspect: Float = 1f): Result? {
        val now = frame.timestamp
        pending?.let {
            if (!it.isDone) return null
            pending = null
            val result = it.get()
            if (now - result.time in 0L..700_000_000L) return result
            worker.execute {
                when {
                    finding -> search.reset()
                    model == null -> builder.reset()
                    else -> reader.reset()
                }
            }
        }
        if (now <= last || now - last < 160_000_000L) return null
        last = now
        val camera = frame.camera
        val pose = camera.pose
        val intrinsics = camera.imageIntrinsics
        val f = intrinsics.focalLength
        val c = intrinsics.principalPoint
        val size = intrinsics.imageDimensions
        val image = try {
            frame.acquireCameraImage()
        } catch (_: NotYetAvailableException) {
            return null
        }
        val gray: ByteArray
        val w = image.width
        val h = image.height
        try {
            check(w == size[0] && h == size[1]) { "Unexpected camera resolution" }
            val plane = image.planes[0]
            val src = plane.buffer.duplicate()
            val start = src.position()
            val stride = plane.pixelStride
            gray = ByteArray(w * h)
            for (y in 0 until h) {
                val row = start + y * plane.rowStride
                if (stride == 1) {
                    src.position(row)
                    src.get(gray, y * w, w)
                } else {
                    for (x in 0 until w) gray[y * w + x] = src.get(row + x * stride)
                }
            }
        } finally {
            image.close()
        }

        val world = SceneTransforms.worldFromCamera(pose)
        val corners = if (model == null && !finding) previewCorners(frame) else null
        pending = worker.submit<Result> {
            val view = vision.extract(gray, w, h, f[0].toDouble(), f[1].toDouble(),
                c[0].toDouble(), c[1].toDouble(), world, now)
            if (finding) {
                val marker = search.observe(view)
                val hint = when {
                    search.ambiguous() -> "Similar places. Aim at a different saved sign or corner."
                    search.count() > 0 -> "Keep it in view. Slide your phone a few centimetres."
                    else -> "Look at a saved doorway or sign. Include the area around it."
                }
                Result(now, pose, hint, search.count(), marker, candidate = search.index(),
                    ambiguous = search.ambiguous(), checked = search.checked())
            } else if (model == null) {
                val capture = builder.observe(view)
                if (capture == null) Result(now, pose, builder.hint)
                else Result(now, pose, "Entrance checked", marker = capture.marker,
                    bytes = capture.model.encode(),
                    preview = preview(gray, w, h, requireNotNull(corners), aspect))
            } else {
                val marker = reader.observe(view)
                val count = reader.count()
                val hint = if (count > 0) "Keep it in view. Slide your phone a few centimetres."
                    else "Match the photo. Include the same surroundings."
                Result(now, pose, hint, count, marker)
            }
        }
        return null
    }

    private fun previewCorners(frame: Frame): FloatArray {
        fun buffer() = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val input = buffer()
        input.put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
        input.rewind()
        val out = buffer()
        frame.transformCoordinates2d(Coordinates2d.VIEW_NORMALIZED, input,
            Coordinates2d.IMAGE_PIXELS, out)
        out.rewind()
        return FloatArray(8).also { out.get(it) }
    }

    private fun preview(gray: ByteArray, w: Int, h: Int, corners: FloatArray, aspect: Float): ByteArray {
        val width = 240
        val height = (width * aspect).toInt().coerceIn(100, 640)
        val pixels = IntArray(width * height) { i ->
            val u = (i % width + .5f) / width
            val v = (i / width + .5f) / height
            fun coord(j: Int): Int {
                val top = corners[j] * (1 - u) + corners[j + 2] * u
                val bottom = corners[j + 4] * (1 - u) + corners[j + 6] * u
                return (top * (1 - v) + bottom * v).toInt()
            }
            val value = gray[coord(1).coerceIn(0, h - 1) * w +
                coord(0).coerceIn(0, w - 1)].toInt() and 255
            Color.rgb(value, value, value)
        }
        val image = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        try {
            return ByteArrayOutputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            image.recycle()
        }
    }
}
