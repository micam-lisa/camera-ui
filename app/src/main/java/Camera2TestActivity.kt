package org.micam.lisa.camera

import android.os.Bundle
import android.util.Log
import android.view.TextureView
import androidx.appcompat.app.AppCompatActivity
import org.micam.lisa.core.CameraCore
import org.micam.lisa.core.CameraMode
import org.micam.lisa.core.CoreConfig
import java.io.File

/**
 * Tap-free Camera2 trigger harness (adb-driven verification):
 *
 *   adb shell am start -n org.micam.lisa.camera/.Camera2TestActivity
 *   adb logcat -s Camera2Test
 *
 * Sequence: bind (EIS ON) -> still -> 3s video -> rebind (EIS OFF) -> still.
 * Grants required beforehand:
 *   adb shell pm grant org.micam.lisa.camera android.permission.CAMERA
 *   adb shell pm grant org.micam.lisa.camera android.permission.RECORD_AUDIO
 * Results are logged as `RESULT <step>=PASS|FAIL ...` under tag Camera2Test.
 * Output files land in cacheDir/cameratest/ (pull with run-as).
 */
// Harness requires CAMERA granted via pm grant (documented above); CameraCore.bind
// itself guards and reports denial via onError -> logged FAIL.
@android.annotation.SuppressLint("MissingPermission")
class Camera2TestActivity : AppCompatActivity() {

    private lateinit var core: CameraCore
    private lateinit var textureView: TextureView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        core = CameraCore(applicationContext)
        textureView = TextureView(this).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(320, 240)
        }
        val root = android.widget.FrameLayout(this).apply {
            addView(textureView, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        setContentView(root)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                runSequence()
            }
            override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) = Unit
        }
    }

    private fun stillConfig(eisMode: Int) = CoreConfig(
        facingBack = true,
        mode = CameraMode.PHOTO,
        jpegWidth = 1920,
        jpegHeight = 1440,
        videoWidth = 1280,
        videoHeight = 720,
        videoFps = 30,
        videoStabilizationMode = eisMode,
    )

    private fun runNativeKernelProbe() {
        val px = ByteArray(5 * 5 * 4)
        for (i in 0 until 25) {
            px[i * 4] = 100; px[i * 4 + 1] = 100; px[i * 4 + 2] = 100; px[i * 4 + 3] = 0xFF.toByte()
        }
        val centre = (2 * 5 + 2) * 4
        px[centre] = 0xFF.toByte(); px[centre + 1] = 0xFF.toByte(); px[centre + 2] = 0xFF.toByte()
        val before = px[centre].toInt() and 0xFF
        org.micam.lisa.nativelib.NativeKernels.boxBlur(px, 5, 5, radius = 1)
        val after = px[centre].toInt() and 0xFF
        log("JNI boxBlur nativeAvailable=${org.micam.lisa.nativelib.NativeKernels.isNativeAvailable} centre $before->$after ${if (after < before) "PASS" else "FAIL"}")
    }

    private fun runSequence() {
        runNativeKernelProbe()
        val dir = File(cacheDir, "cameratest").apply { mkdirs() }
        // Exercise analyzer attach paths (barcode + face) without subjects:
        // session must configure with analysis readers and not crash.
        core.faceAnalysisEnabled = true
        core.onFace = { rect, smile, _, _ ->
            log("FACE rect=$rect smile=$smile")
        }
        core.onBarcode = { code -> log("BARCODE $code") }
        log("STARTUP bind still+eis1")
        core.bind(this, textureView, stillConfig(eisMode = 1), onReady = {
            log("BIND eis1=PASS")
            val still1 = File(dir, "still_eis1.jpg")
            core.takePhoto(still1) { saved ->
                log("STILL eis1=${if (saved != null && saved.exists() && saved.length() > 0) "PASS size=" + saved.length() else "FAIL"}")
                val video = File(dir, "video_eis1.mp4")
                log("VIDEO start")
                core.startRecording(video, withAudio = false) {
                    log("VIDEO finished size=${video.length()}")
                }
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (core.isRecording) core.stopRecording()
                    log("VIDEO still_eis1 done size=${video.length()} pass=${video.length() > 10000}")
                    log("REBIND eis0")
                    core.bind(this@Camera2TestActivity, textureView, stillConfig(eisMode = 0), onReady = {
                        log("BIND eis0=PASS")
                        val still0 = File(dir, "still_eis0.jpg")
                        core.takePhoto(still0) { s0 ->
                            log("STILL eis0=${if (s0 != null && s0.exists() && s0.length() > 0) "PASS size=" + s0.length() else "FAIL"}")
                            log("SEQUENCE DONE")
                            // Phase 2: BARCODE mode session (analysis reader attach).
                            core.bind(this@Camera2TestActivity, textureView,
                                stillConfig(eisMode = 1).copy(mode = org.micam.lisa.core.CameraMode.BARCODE),
                                onReady = {
                                    log("BIND barcode=PASS")
                                    log("SEQUENCE DONE")
                                    core.unbindAll()
                                    finish()
                                },
                                onError = { e ->
                                    log("BIND barcode=FAIL ${e.message}")
                                    log("SEQUENCE DONE")
                                    core.unbindAll()
                                    finish()
                                })
                        }
                    }, onError = { e ->
                        log("BIND eis0=FAIL ${e.message}")
                        finish()
                    })
                }, 6000)
            }
        }, onError = { e ->
            log("BIND eis1=FAIL ${e.message}")
            finish()
        })
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
    }

    override fun onDestroy() {
        core.unbindAll()
        super.onDestroy()
    }

    private companion object { const val TAG = "Camera2Test" }
}
