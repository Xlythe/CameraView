package com.xlythe.sample.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
import com.xlythe.view.camera.gl.FaceMask
import com.xlythe.view.camera.gl.FaceProp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.cos
import kotlin.math.sin

/**
 * The sample's face mask: a wireframe of light over the face, gold while the face smiles, and a
 * halo of gold round the head that passes behind it.
 *
 * The face landmarker's model is about 4 MB, so, as the Java sample's palm timer does with its
 * model, it is downloaded the first time the mask is put on, rather than shipped inside the
 * sample, and kept in the app's files after that.
 */
object FaceMasks {
    /** Where Google publishes the face landmarker model the mask's faces are found with. */
    const val MODEL_URL = "https://storage.googleapis.com/mediapipe-models/" +
        "face_landmarker/face_landmarker/float16/1/face_landmarker.task"

    /**
     * The lowest API the mask is offered on. The sample takes the newest MediaPipe, whose tasks
     * need API 28 from 1.3.0, and its manifest lets the rest of it run below that.
     */
    const val MEDIAPIPE_MIN_SDK = Build.VERSION_CODES.P

    /** How long the model's server may take to answer or send each piece, in ms. */
    private const val TIMEOUT_MILLIS = 30_000

    /** The halo: round the head at the brows, wider than the head, in centimetres. */
    private const val HALO_HEIGHT = 5f
    private const val HALO_DEPTH = -1f
    private const val HALO_RADIUS = 10f
    private const val HALO_TUBE = 0.6f

    /** Whether the mask can be offered here. */
    fun isAvailable(): Boolean = Build.VERSION.SDK_INT >= MEDIAPIPE_MIN_SDK

    /** The mask, its model fetched first if it isn't here yet. */
    @Throws(IOException::class)
    suspend fun load(context: Context): FaceMask = withContext(Dispatchers.IO) {
        val model = download(File(context.filesDir, FaceMask.DEFAULT_MODEL_ASSET))
        val resources = context.resources
        FaceMask(BitmapFactory.decodeResource(resources, R.drawable.face_mask_wire)).apply {
            setModel(model)
            // Light, so it brightens the face rather than covering it.
            setBlendMode(FaceMask.BLEND_SCREEN)
            setExpressionTexture(FaceMask.EXPRESSION_SMILE,
                BitmapFactory.decodeResource(resources, R.drawable.face_mask_wire_smile))
            setProp(halo())
        }
    }

    /** The model, downloaded into a file the first time and read from it after. */
    @Throws(IOException::class)
    private fun download(model: File): File {
        if (model.isFile) {
            return model
        }
        // Written beside it and renamed once whole, so a download cut short is not a model.
        val partial = File(model.path + ".part")
        val connection = URL(MODEL_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MILLIS
        connection.readTimeout = TIMEOUT_MILLIS
        try {
            connection.inputStream.use { input ->
                FileOutputStream(partial).use { output -> input.copyTo(output, 64 * 1024) }
            }
        } finally {
            connection.disconnect()
        }
        if (!partial.renameTo(model)) {
            throw IOException("The face model could not be moved into place")
        }
        return model
    }

    /** A ring of gold round the head at the brows, in the canonical face's space. */
    private fun halo(): FaceProp {
        val around = 72
        val across = 8
        val positions = FloatArray(around * across * 3)
        val coordinates = FloatArray(around * across * 2)
        for (i in 0 until around) {
            val a = 2 * Math.PI * i / around
            for (j in 0 until across) {
                val b = 2 * Math.PI * j / across
                val r = HALO_RADIUS + HALO_TUBE * cos(b)
                val at = i * across + j
                positions[at * 3] = (r * sin(a)).toFloat()
                positions[at * 3 + 1] = (HALO_HEIGHT + HALO_TUBE * sin(b)).toFloat()
                positions[at * 3 + 2] = (HALO_DEPTH + r * cos(a)).toFloat()
                // Across the tube, the texture's gradient: bright on top, deeper beneath.
                coordinates[at * 2] = 0.5f
                coordinates[at * 2 + 1] = (0.5 - 0.5 * sin(b)).toFloat()
            }
        }
        val triangles = ShortArray(around * across * 6)
        var t = 0
        for (i in 0 until around) {
            for (j in 0 until across) {
                val a = i * across + j
                val b = ((i + 1) % around) * across + j
                val c = ((i + 1) % around) * across + (j + 1) % across
                val d = i * across + (j + 1) % across
                for (index in intArrayOf(a, b, c, a, c, d)) {
                    triangles[t++] = index.toShort()
                }
            }
        }
        return FaceProp(positions, coordinates, triangles, gold())
    }

    /** A gold gradient, light at the top and deep at the bottom. */
    private fun gold(): Bitmap {
        val texture = Bitmap.createBitmap(4, 64, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, 64f, 0xFFFFF1B8.toInt(), 0xFFC98A12.toInt(),
                Shader.TileMode.CLAMP)
        }
        Canvas(texture).drawRect(0f, 0f, 4f, 64f, paint)
        return texture
    }
}
