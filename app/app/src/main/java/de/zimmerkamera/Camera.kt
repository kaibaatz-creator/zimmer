package de.zimmerkamera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Range
import android.view.OrientationEventListener
import android.view.Surface
import org.webrtc.EglBase
import org.webrtc.SurfaceTextureHelper
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoFrame
import kotlin.math.abs

data class Cam(val id: String, val name: String, val front: Boolean)
data class Quality(val w: Int, val h: Int, val rate: Int)

val QUALITY = mapOf("high" to Quality(1920, 1080, 6_000_000), "mid" to Quality(1280, 720, 3_000_000), "low" to Quality(640, 360, 500_000))

/** Kamera ohne Vorschau, läuft auch bei ausgeschaltetem Bildschirm. */
class Camera(ctx: Context, egl: EglBase.Context, private val onFrame: (VideoFrame) -> Unit, private val onError: (String) -> Unit) {
    private val manager = ctx.getSystemService(CameraManager::class.java)
    private val helper = SurfaceTextureHelper.create("kamera", egl)
    private val handler = helper.handler
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var generation = 0
    @Volatile private var held = 0              // wie das Handy gehalten wird, in Grad
    @Volatile var isOpen = false; private set
    @Volatile var lastFrame = 0L; private set
    private var info: CameraCharacteristics? = null
    private var night = false
    private var torch = false

    private val tilt = object : OrientationEventListener(ctx) {
        override fun onOrientationChanged(deg: Int) {
            if (deg == ORIENTATION_UNKNOWN) return
            val near = (deg + 45) / 90 * 90
            if (abs(deg - near) < 30) held = near % 360
        }
    }

    val list: List<Cam> = run {
        val count = HashMap<String, Int>()
        manager.cameraIdList.map { id ->
            val front = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val kind = if (front) "Frontkamera" else "Rückkamera"
            val n = (count[kind] ?: 0) + 1; count[kind] = n
            Cam(id, if (n > 1) "$kind $n" else kind, front)
        }
    }

    fun hasTorch(id: String) = manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

    @SuppressLint("MissingPermission")
    fun open(cam: Cam, q: Quality, nightMode: Boolean) {
        close()
        val gen = ++generation
        isOpen = true; night = nightMode; torch = false
        lastFrame = System.currentTimeMillis()
        tilt.enable()
        handler.post {
            try {
                val c = manager.getCameraCharacteristics(cam.id); info = c
                val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(SurfaceTexture::class.java)
                val fit = sizes.filter { it.width <= q.w && it.height <= q.h }.ifEmpty { listOf(sizes.minBy { it.width * it.height }) }
                val size = fit.maxBy { it.width * it.height }
                val sensor = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                helper.setTextureSize(size.width, size.height)
                val s = Surface(helper.surfaceTexture); surface = s
                val turn = Matrix().apply {
                    preTranslate(.5f, .5f); if (cam.front) preScale(-1f, 1f); preRotate(-sensor.toFloat()); preTranslate(-.5f, -.5f)
                }
                manager.openCamera(cam.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) {
                        if (gen != generation) { d.close(); return }
                        device = d
                        d.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(cs: CameraCaptureSession) {
                                if (gen != generation) return
                                session = cs
                                apply()
                                helper.startListening { f ->
                                    lastFrame = System.currentTimeMillis()
                                    val rot = if (cam.front) (sensor + 360 - held) % 360 else (sensor + held) % 360
                                    val b = f.buffer as TextureBufferImpl
                                    val out = VideoFrame(b.applyTransformMatrix(turn, b.width, b.height), rot, f.timestampNs)
                                    try { onFrame(out) } finally { out.release() }
                                }
                            }
                            override fun onConfigureFailed(cs: CameraCaptureSession) = fail(gen, "Kamera ließ sich nicht einrichten")
                        }, handler)
                    }
                    override fun onDisconnected(d: CameraDevice) { d.close(); fail(gen, "Kamera wird von einer anderen App benutzt") }
                    override fun onError(d: CameraDevice, code: Int) { d.close(); fail(gen, "Kamerafehler $code") }
                }, handler)
            } catch (e: Exception) { Log.w("ZK", "Kamera öffnen", e); fail(gen, "Kamera ließ sich nicht öffnen") }
        }
    }

    private fun fail(gen: Int, text: String) { if (gen == generation) { isOpen = false; onError(text) } }

    private fun apply() {
        val d = device ?: return; val s = surface ?: return; val c = info ?: return
        try {
            val r = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            r.addTarget(s)
            r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            r.set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.filter { it.upper in 10..30 }.orEmpty()
            val fps: Range<Int>? = if (night) ranges.minWithOrNull(compareBy({ it.lower }, { it.upper }))
                else ranges.minWithOrNull(compareBy({ 30 - it.upper }, { abs(it.lower - 15) }))
            if (fps != null) r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            if (night) c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let {
                r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it.upper / 2)
            }
            val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            if (af != null && CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in af)
                r.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            session?.setRepeatingRequest(r.build(), null, handler)
        } catch (e: Exception) { Log.w("ZK", "Kamera einstellen", e) }
    }

    fun setTorch(on: Boolean) { handler.post { torch = on; apply() } }

    fun close() {
        if (!isOpen && device == null && surface == null) return
        isOpen = false
        generation++
        tilt.disable()
        helper.stopListening()
        handler.post {
            session = null
            try { device?.close() } catch (_: Exception) {}
            device = null
            surface?.release(); surface = null
        }
    }

    fun dispose() { close(); handler.post { }; helper.dispose() }
}
