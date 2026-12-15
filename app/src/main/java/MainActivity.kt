package org.micam.lisa.camera

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.util.Size
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import android.view.TextureView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.micam.lisa.config.LisaCameraConfig
import org.micam.lisa.core.CameraCore
import org.micam.lisa.core.CameraMode
import org.micam.lisa.core.CapabilityProbe
import org.micam.lisa.core.CamCapabilities
import org.micam.lisa.core.ColorFilter
import org.micam.lisa.core.CoreConfig
import org.micam.lisa.core.PostProcess
import org.micam.lisa.core.VerboseLog
import org.micam.lisa.eis.EisNegotiator
import org.micam.lisa.eis.SoftwareEisController
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow

/**
 * MiCam Lisa — AOSP camera app for Xiaomi 11 Lite 5G NE (`lisa`), Android 17.
 *
 * Thin UI over `camera-core` (capture pipeline) + `eis-engine`
 * (stabilisation negotiation/fallback) + `device-lisa-config` (lens roles).
 * Every feature is gated on the runtime HAL probe and degrades with an
 * explicit reason instead of failing silently — see the feature matrix in
 * `re-camera-app`.
 */
// Permission flow is guarded at every entry (onCreate check, permission-result
// check, bindCurrent check, CameraCore.bind guard); the lint detector cannot
// follow the debounced/callback call chains, hence one class-level suppression.
@android.annotation.SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    private lateinit var previewView: TextureView
    private lateinit var eisBadge: TextView
    private lateinit var shutterButton: Button
    private lateinit var thumbnail: ImageButton
    private lateinit var lensSpinner: Spinner
    private lateinit var resSpinner: Spinner
    private lateinit var manualPanel: View
    private lateinit var isoSeek: SeekBar
    private lateinit var shutterSeek: SeekBar
    private lateinit var isoLabel: TextView
    private lateinit var shutterLabel: TextView
    private lateinit var focusSeek: SeekBar
    private lateinit var focusLabel: TextView
    private lateinit var eisToggle: CheckBox
    private lateinit var torchToggle: CheckBox
    private lateinit var watermarkToggle: CheckBox
    private lateinit var voiceToggle: CheckBox
    private lateinit var burstSpinner: Spinner
    private lateinit var zoomSeek: SeekBar
    private lateinit var filterButton: Button
    private lateinit var docButton: Button

    private lateinit var core: CameraCore
    private var eisController: SoftwareEisController? = null
    private var recognizer: SpeechRecognizer? = null

    private var capsByRole: Map<LisaCameraConfig.LensRole, CamCapabilities> = emptyMap()
    private var currentRole: LisaCameraConfig.LensRole = LisaCameraConfig.LensRole.WIDE
    private var currentMode: CameraMode = CameraMode.PHOTO
    private var eisDecision: EisNegotiator.Decision? = null
    private var lastSavedUri: Uri? = null
    private var timelapseActive = false
    private var currentFilter: ColorFilter = ColorFilter.NONE
    private var docMode: Int = 0 // 0=off, 1=enhance, 2=binary
    private lateinit var teleToggle: CheckBox
    private lateinit var motionToggle: CheckBox
    private lateinit var ambiToggle: CheckBox
    private lateinit var aiToggle: CheckBox
    private lateinit var nightVidToggle: CheckBox
    private lateinit var proVidToggle: CheckBox
    private lateinit var heicToggle: CheckBox
    private lateinit var gestureToggle: CheckBox
    private var lastGestureTriggerMs = 0L
    private var lastBindKey: String? = null
    private var lastBindSucceeded = false
    private lateinit var teleTextView: TextView
    private var ambiRunnable: Runnable? = null
    private lateinit var hdrToggle: CheckBox
    private lateinit var smileToggle: CheckBox
    private lateinit var beautyToggle: CheckBox
    private lateinit var autoZoomToggle: CheckBox
    private lateinit var dollyToggle: CheckBox
    private var lastFace: FloatArray? = null // l,t,r,b fractions
    private var lastSmileTriggerMs = 0L
    private var clonePlate: File? = null
    private var forceSwLevel: Int = 0 // 0=HW negotiate, 1=SW smooth (Steady), 2=SW fast (OIS-emu/Steady PRO)
    private var freezeClip: File? = null
    private val bindHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingBind: Runnable? = null
    private var panoramaFrames: List<File> = emptyList()
    private val timelapseFrames = mutableListOf<File>()

    private val isoSteps = listOf(100, 200, 400, 800, 1600, 3200)
    private val shutterStepsSec = listOf(0.001, 0.002, 0.004, 0.008, 0.016, 0.033, 0.066, 0.125, 0.25, 0.5, 1.0, 2.0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        core = CameraCore(applicationContext)
        setContentView(R.layout.activity_main)
        bindViews()
        buildModeRow()
        buildBurstSpinner()
        wireControls()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_PERMISSIONS,
            )
        }
        thumbnail.setOnClickListener { openLastCapture() }
        ControlBus.attach(this)
        // adb command surface: extras on the launching intent + anything
        // queued by AdbControlReceiver while we were not running.
        intent?.extras?.takeIf { it.containsKey("cmd") }?.let { ControlBus.dispatch(Bundle(it)) }
        ControlBus.drainPending(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.extras?.takeIf { it.containsKey("cmd") }?.let {
            handleControl(Bundle(it))
        }
    }

    /**
     * adb command handler (see AdbControl.kt for the command set).
     * Called on the main thread from ControlBus / onNewIntent.
     */
    private fun setToggle(box: CheckBox, extras: android.os.Bundle) {
        if (extras.containsKey("on")) box.isChecked = extras.getBoolean("on")
        else box.performClick()
    }

    fun handleControl(extras: android.os.Bundle) {
        val cmd = extras.getString("cmd") ?: "status"
        VerboseLog.i("AdbControl", "cmd=$cmd modeExtra=${extras.getString("mode")} on=${extras.getBoolean("on")}")
        when (cmd.lowercase()) {
            "capture" -> onShutter()
            "video", "video_toggle", "record" -> toggleRecording()
            "mode" -> {
                val name = extras.getString("mode")?.uppercase()
                val mode = CameraMode.entries.firstOrNull { it.name == name }
                if (mode != null) {
                    currentMode = mode
                    buildModeRowHighlight(findViewById(R.id.modeRow))
                    onModeChanged()
                    VerboseLog.i("AdbControl", "mode=$name")
                } else {
                    Log.w("AdbControl", "unknown mode=$name (valid: ${CameraMode.entries.joinToString { it.name }})")
                }
            }
            "eis" -> {
                eisToggle.isChecked = extras.getBoolean("on", eisToggle.isChecked)
                VerboseLog.i("AdbControl", "eis=${eisToggle.isChecked}")
            }
            "torch" -> {
                torchToggle.isChecked = extras.getBoolean("on", torchToggle.isChecked)
                VerboseLog.i("AdbControl", "torch=${torchToggle.isChecked}")
            }
            "filter" -> filterButton.performClick()
            "tele" -> {
                val text = extras.getString("teleText")
                val on = if (extras.containsKey("on")) extras.getBoolean("on") else !teleToggle.isChecked
                teleToggle.isChecked = on
                setTeleprompter(on, text)
            }
            "motion" -> setToggle(motionToggle, extras)
            "ambilight" -> setToggle(ambiToggle, extras)
            "ai" -> setToggle(aiToggle, extras)
            "nightvid" -> setToggle(nightVidToggle, extras)
            "provid" -> setToggle(proVidToggle, extras)
            "heic" -> setToggle(heicToggle, extras)
            "gesture" -> setToggle(gestureToggle, extras)
            "hdr" -> setToggle(hdrToggle, extras)
            "smile" -> setToggle(smileToggle, extras)
            "beauty" -> setToggle(beautyToggle, extras)
            "autzoom", "autozoom" -> setToggle(autoZoomToggle, extras)
            "dolly" -> setToggle(dollyToggle, extras)
            "watermark" -> setToggle(watermarkToggle, extras)
            "voice" -> setToggle(voiceToggle, extras)
            "doc" -> docButton.performClick()
            "sw" -> {
                forceSwLevel = when (extras.getString("level")?.lowercase()) {
                    "hw", "off" -> 0
                    "swfast", "ois" -> 2
                    "sw" -> 1
                    else -> if (extras.containsKey("on")) {
                        if (extras.getBoolean("on")) 1 else 0
                    } else {
                        (forceSwLevel + 1) % 3
                    }
                }
                if (forceSwLevel > 0 && !eisToggle.isChecked) eisToggle.isChecked = true
                    VerboseLog.i("AdbControl", "forceSwLevel=$forceSwLevel")
                scheduleBind()
            }
            "lens" -> {
                val role = extras.getString("role")?.uppercase()
                val idx = (0 until lensSpinner.count).firstOrNull {
                    lensSpinner.getItemAtPosition(it)?.toString() == role
                }
                if (idx != null) {
                    lensSpinner.setSelection(idx)
                    VerboseLog.i("AdbControl", "lens=$role idx=$idx")
                } else {
                    Log.w("AdbControl", "lens role=$role not in spinner (roles=${capsByRole.keys})")
                }
            }
            "verbose" -> {
                val on = if (extras.containsKey("on")) extras.getBoolean("on")
                else !org.micam.lisa.core.VerboseLog.enabled
                org.micam.lisa.core.VerboseLog.setVerboseEnabled(on)
                eisController?.verboseEnabled = on
                Log.i("AdbControl", "verbose=$on")
            }
            "status" -> {
                val onToggles = listOf(
                    "eis" to eisToggle, "torch" to torchToggle, "watermark" to watermarkToggle,
                    "voice" to voiceToggle, "tele" to teleToggle, "motion" to motionToggle,
                    "ambi" to ambiToggle, "ai" to aiToggle, "nightvid" to nightVidToggle,
                    "provideo" to proVidToggle, "heic" to heicToggle, "gesture" to gestureToggle,
                    "hdr" to hdrToggle, "smile" to smileToggle, "beauty" to beautyToggle,
                    "autozoom" to autoZoomToggle, "dolly" to dollyToggle,
                ).filter { it.second.isChecked }.joinToString(",") { it.first }
                Log.i(
                    "AdbControl",
                    "status mode=$currentMode eis=${eisToggle.isChecked} decision=${eisDecision?.path} verbose=${org.micam.lisa.core.VerboseLog.enabled} " +
                        "recording=${core.isRecording} roles=${capsByRole.keys} filter=$currentFilter doc=$docMode toggles=[$onToggles]",
                )
                eisBadge.text = "adb status logged (logcat -s AdbControl)"
            }
            "quit", "finish" -> finish()
            else -> Log.w("AdbControl", "unknown cmd=$cmd")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            Toast.makeText(this, R.string.permission_rationale, Toast.LENGTH_LONG).show()
        }
    }

    override fun onPause() {
        super.onPause()
        stopTimelapse()
        stopSoftwareEis()
        recognizer?.cancel()
    }

    override fun onDestroy() {
        ControlBus.detach(this)
        core.unbindAll()
        recognizer?.destroy()
        super.onDestroy()
    }

    // -- setup ---------------------------------------------------------------

    private fun bindViews() {
        previewView = findViewById(R.id.previewView)
        eisBadge = findViewById(R.id.eisBadge)
        shutterButton = findViewById(R.id.shutterButton)
        shutterButton.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(0xFFFFFFFF.toInt())
            setStroke(6, 0xFF888888.toInt())
        }
        thumbnail = findViewById(R.id.thumbnail)
        lensSpinner = findViewById(R.id.lensSpinner)
        resSpinner = findViewById(R.id.resSpinner)
        manualPanel = findViewById(R.id.manualPanel)
        isoSeek = findViewById(R.id.isoSeek)
        shutterSeek = findViewById(R.id.shutterSeek)
        isoLabel = findViewById(R.id.isoLabel)
        shutterLabel = findViewById(R.id.shutterLabel)
        focusSeek = findViewById(R.id.focusSeek)
        focusLabel = findViewById(R.id.focusLabel)
        eisToggle = findViewById(R.id.eisToggle)
        torchToggle = findViewById(R.id.torchToggle)
        watermarkToggle = findViewById(R.id.watermarkToggle)
        voiceToggle = findViewById(R.id.voiceToggle)
        burstSpinner = findViewById(R.id.burstSpinner)
        zoomSeek = findViewById(R.id.zoomSeek)
        filterButton = findViewById(R.id.filterButton)
        docButton = findViewById(R.id.docButton)
        teleToggle = findViewById(R.id.teleToggle)
        motionToggle = findViewById(R.id.motionToggle)
        ambiToggle = findViewById(R.id.ambiToggle)
        aiToggle = findViewById(R.id.aiToggle)
        nightVidToggle = findViewById(R.id.nightVidToggle)
        proVidToggle = findViewById(R.id.proVidToggle)
        heicToggle = findViewById(R.id.heicToggle)
        gestureToggle = findViewById(R.id.gestureToggle)
        teleTextView = findViewById(R.id.teleText)
        hdrToggle = findViewById(R.id.hdrToggle)
        smileToggle = findViewById(R.id.smileToggle)
        beautyToggle = findViewById(R.id.beautyToggle)
        autoZoomToggle = findViewById(R.id.autoZoomToggle)
        dollyToggle = findViewById(R.id.dollyToggle)
        findViewById<Button>(R.id.capsButton).setOnClickListener { showCapabilitiesDialog() }
    }

    private fun buildModeRow() {
        val row = findViewById<android.widget.LinearLayout>(R.id.modeRow)
        // MiCam-like order: Pro | Video | Photo | Portrait | Night | Pano | rest
        val displayOrder = listOf(
            CameraMode.PRO, CameraMode.VIDEO, CameraMode.PHOTO, CameraMode.PORTRAIT,
            CameraMode.NIGHT, CameraMode.PANORAMA, CameraMode.SLOW_MOTION,
            CameraMode.TIMELAPSE, CameraMode.SUPERMOON, CameraMode.CLONE, CameraMode.TIMEFREEZE, CameraMode.BARCODE,
        )
        displayOrder.forEach { mode ->
            val chip = Button(this).apply {
                text = mode.label
                textSize = 13f
                setBackgroundColor(Color.TRANSPARENT)
                elevation = 0f
                // MIUIX mode row: white text, selected bold with accent dot.
                paint.isFakeBoldText = (mode == currentMode)
                setTextColor(if (mode == currentMode) Color.WHITE else Color.parseColor("#B3FFFFFF"))
                setPadding(24, 10, 24, 10)
                setOnClickListener {
                    currentMode = mode
                    buildModeRowHighlight(row)
                    onModeChanged()
                }
                tag = mode
            }
            row.addView(chip)
        }
    }

    private fun buildModeRowHighlight(row: android.widget.LinearLayout) {
        for (i in 0 until row.childCount) {
            val chip = row.getChildAt(i) as Button
            val selected = chip.tag == currentMode
            chip.paint.isFakeBoldText = selected
            chip.setTextColor(if (selected) Color.WHITE else Color.parseColor("#B3FFFFFF"))
        }
    }

    private fun buildBurstSpinner() {
        val counts = listOf("1", "3", "5", "10")
        burstSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, counts)
    }

    private fun wireControls() {
        var lastLensPos = -1
        lensSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos == lastLensPos) return
                lastLensPos = pos
                val label = lensSpinner.selectedItem?.toString() ?: return
                currentRole = runCatching { LisaCameraConfig.LensRole.valueOf(label) }
                    .getOrDefault(LisaCameraConfig.LensRole.WIDE)
                populateResSpinner()
                scheduleBind()
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        resSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = scheduleBind()
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        val faceToggleListener = android.widget.CompoundButton.OnCheckedChangeListener { _, _ ->
            core.faceAnalysisEnabled =
                smileToggle.isChecked || beautyToggle.isChecked || autoZoomToggle.isChecked
            scheduleBind()
        }
        smileToggle.setOnCheckedChangeListener(faceToggleListener)
        beautyToggle.setOnCheckedChangeListener(faceToggleListener)
        autoZoomToggle.setOnCheckedChangeListener(faceToggleListener)
        core.onFace = { rect, smiling, iw, ih ->
            VerboseLog.i("FaceTrace", "face smile=$smiling rect=$rect img=${iw}x$ih")
            runOnUiThread {
                if (iw > 0 && ih > 0) {
                    lastFace = floatArrayOf(
                        rect.left.toFloat() / iw, rect.top.toFloat() / ih,
                        rect.right.toFloat() / iw, rect.bottom.toFloat() / ih,
                    )
                }
                if (autoZoomToggle.isChecked) {
                    core.setZoom(org.micam.lisa.core.FaceEffects.autoZoomRatio(rect.width().toFloat(), iw))
                }
                // TrackFocus: metering region follows the detected face.
                core.setAfRegion(android.graphics.Rect(rect))
                val now = System.currentTimeMillis()
                if (smileToggle.isChecked && smiling > 0.8f && now - lastSmileTriggerMs > 1500) {
                    lastSmileTriggerMs = now
                    capturePhoto()
                }
            }
        }
        teleToggle.setOnCheckedChangeListener { _, on -> setTeleprompter(on) }
        aiToggle.setOnCheckedChangeListener { _, on ->
            // Stock AI-video-enhanced forces EIS on; vendor pipeline unavailable,
            // so the app-layer equivalent forces the negotiated EIS path on.
            if (on && !eisToggle.isChecked) eisToggle.isChecked = true
            VerboseLog.i("AdbControl", "aiVideo=$on (EIS forced=${eisToggle.isChecked})")
        }
        nightVidToggle.setOnCheckedChangeListener { _, _ -> scheduleBind() }
        gestureToggle.setOnCheckedChangeListener { _, on ->
            core.gestureAnalysisEnabled = on
            VerboseLog.i("AdbControl", "gestureAnalysis=$on")
            scheduleBind()
        }
        core.onPalm = { l, tp, r, b, _, _ ->
            val now = System.currentTimeMillis()
            if (now - lastGestureTriggerMs > 1500) {
                lastGestureTriggerMs = now
                runOnUiThread {
                    VerboseLog.i("AdbControl", "palm trigger rect=$l,$tp-$r,$b -> capture")
                    capturePhoto()
                }
            }
        }
        proVidToggle.setOnCheckedChangeListener { _, _ -> scheduleBind() }
        heicToggle.setOnCheckedChangeListener { _, _ -> scheduleBind() }
        eisToggle.setOnCheckedChangeListener { _, _ -> scheduleBind() }
        eisToggle.setOnLongClickListener {
            forceSwLevel = (forceSwLevel + 1) % 3
            if (forceSwLevel > 0 && !eisToggle.isChecked) eisToggle.isChecked = true
            VerboseLog.i("AdbControl", "forceSwLevel=$forceSwLevel (long-press; 0=HW 1=SW 2=SWfast/OIS-emu)")
            scheduleBind()
            true
        }
        torchToggle.setOnCheckedChangeListener { _, on -> core.setTorch(on) }
        voiceToggle.setOnCheckedChangeListener { _, on ->
            if (on) startVoiceShutter() else recognizer?.cancel()
        }
        shutterButton.setOnClickListener { onShutter() }
        findViewById<Button>(R.id.lensCycleButton).setOnClickListener {
            val count = lensSpinner.count
            if (count > 0) {
                lensSpinner.setSelection((lensSpinner.selectedItemPosition + 1) % count)
            }
        }
        // Sane Night/Pro manual defaults (slider 0 = 1ms/ISO100 hangs/dark):
        isoSeek.progress = 50      // mid ISO
        shutterSeek.progress = 70  // long-ish exposure end
        docButton.setOnClickListener { view ->
            docMode = (docMode + 1) % 3
            (view as Button).text = "Doc: " + when (docMode) {
                1 -> "Enhance"; 2 -> "Binary"; else -> "Off"
            }
        }
        core.onBarcode = { code ->
            runOnUiThread { eisBadge.text = "Code: $code" }
        }
        filterButton.setOnClickListener { view ->
            val next = ColorFilter.entries[(currentFilter.ordinal + 1) % ColorFilter.entries.size]
            currentFilter = next
            (view as Button).text = "Filter: ${next.label}"
        }
        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) core.setZoom(0.6f * 10f.pow(p / 100f))
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
        val manualListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) = updateManualLabels()
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = scheduleBind()
        }
        isoSeek.setOnSeekBarChangeListener(manualListener)
        focusSeek.setOnSeekBarChangeListener(manualListener)
        shutterSeek.setOnSeekBarChangeListener(manualListener)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    // -- probing / binding ---------------------------------------------------

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    private fun startCamera() {
        val allCaps = CapabilityProbe.probeAll(this)
        capsByRole = allCaps.associateBy { caps ->
            LisaCameraConfig.classify(
                focalLengthsMm = caps.focalLengthsMm,
                minFocusDistanceM = caps.minFocusDistance,
                facingBack = caps.facingBack,
                maxPixelCount = (caps.maxJpegSize?.let { it.width.toLong() * it.height } ?: 0L) / 1_000_000,
            )
        }
        if (capsByRole.isEmpty()) {
            Toast.makeText(this, "No cameras advertised by this HAL", Toast.LENGTH_LONG).show()
            return
        }
        currentRole = when {
            LisaCameraConfig.LensRole.WIDE in capsByRole -> LisaCameraConfig.LensRole.WIDE
            else -> capsByRole.keys.first()
        }
        val roles = capsByRole.keys.map { it.name }
        lensSpinner.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, roles)
        lensSpinner.setSelection(roles.indexOf(currentRole.name).coerceAtLeast(0))
        populateResSpinner()
        bindCurrent()
    }

    private fun currentCaps(): CamCapabilities? = capsByRole[currentRole]

    private fun populateResSpinner() {
        val caps = currentCaps() ?: return
        val sizes = (caps.jpegSizes + caps.videoSizes).distinct()
            .sortedByDescending { it.width.toLong() * it.height }
            .take(8)
        val labels = sizes.map { size ->
            val mp = size.width.toLong() * size.height / 1_000_000
            if (mp >= 60) "${size.width}×${size.height} (${mp}MP)" else "${size.width}×${size.height}"
        }
        resSpinner.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        updateManualLabels()
    }

    private fun selectedSize(): Size? {
        val caps = currentCaps() ?: return null
        val sizes = (caps.jpegSizes + caps.videoSizes).distinct()
            .sortedByDescending { it.width.toLong() * it.height }
            .take(8)
        return sizes.getOrNull(resSpinner.selectedItemPosition)
    }

    /**
     * Debounced rebind: spinner/mode/manual storms collapsed into one bind
     * (verification bundle showed rapid CONNECT/DISCONNECT churn). Captures
     * issued meanwhile are queued safely by camera-core's CaptureQueue.
     */
    private fun scheduleBind() {
        pendingBind?.let { bindHandler.removeCallbacks(it) }
        val r = Runnable {
            try {
                bindCurrent()
            } catch (e: SecurityException) {
                Log.e(TAG, "scheduled bind denied", e)
            }
        }
        pendingBind = r
        bindHandler.postDelayed(r, 300)
    }

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    private fun bindCurrent() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val caps = currentCaps() ?: return
        val negotiated = EisNegotiator.decide(
            userEnabled = eisToggle.isChecked,
            advertisedStabModes = caps.videoStabilizationModes,
            advertisedOisModes = caps.opticalStabilizationModes,
        )
        val decision = if (forceSwLevel > 0 && eisToggle.isChecked) {
            // adb-forced software fallback (verification of the SW path on
            // hardware whose HAL advertises HW EIS). See EisNegotiator docs.
            val d = negotiated.copy(
                path = EisNegotiator.Path.SOFTWARE_FALLBACK,
                controlVideoStabilizationMode = EisNegotiator.STAB_OFF,
                reason = "forced SW level=$forceSwLevel via adb/long-press (HW available: ${negotiated.path})",
            )
            VerboseLog.i("AdbControl", "forceSwLevel override: $d")
            d
        } else {
            negotiated
        }
        eisDecision = decision
        val size = selectedSize()
        val manual = currentMode == CameraMode.NIGHT || currentMode == CameraMode.PRO ||
            (currentMode == CameraMode.VIDEO && proVidToggle.isChecked)
        manualPanel.visibility = if (manual && caps.manualSensorControl) View.VISIBLE else View.GONE
        val config = CoreConfig(
            cameraId = caps.cameraId,
            facingBack = caps.facingBack,
            mode = currentMode,
            jpegWidth = size?.width,
            jpegHeight = size?.height,
            videoWidth = size?.width,
            videoHeight = size?.height,
            videoFps = when {
                currentMode == CameraMode.SLOW_MOTION -> 120
                currentMode == CameraMode.VIDEO && nightVidToggle.isChecked -> 15
                else -> null
            },
            exposureCompensation = if (currentMode == CameraMode.VIDEO && nightVidToggle.isChecked) 1 else 0,
            // NightVid low-light floor: fixed 1/30s @ ISO800 when manual advertised
            // (manualExposureNs has priority over EV comp in CameraCore).
            useHeic = heicToggle.isChecked,
            // GCam-recovered CamX HSR session id (amixgraphy config): enables
            // true high-speed session when the HAL accepts it; legacy fallback else.
            sessionOperationMode = if (currentMode == CameraMode.SLOW_MOTION) 61448 else 0,
            videoStabilizationMode = decision.controlVideoStabilizationMode,
            manualExposureNs = when {
                manual && caps.manualSensorControl -> selectedExposureNs()
                currentMode == CameraMode.VIDEO && nightVidToggle.isChecked && caps.manualSensorControl -> 33_333_333L
                else -> null
            },
            manualIso = when {
                manual && caps.manualSensorControl -> selectedIso()
                currentMode == CameraMode.VIDEO && nightVidToggle.isChecked && caps.manualSensorControl -> 800
                else -> null
            },
            manualFocusDistance = if (manual && focusSeek.progress > 0) focusSeek.progress / 10f else null,
            torchOn = torchToggle.isChecked,
        )
        val bindKey = listOf(
            config.cameraId, config.mode.name, config.jpegWidth, config.jpegHeight,
            config.videoStabilizationMode, config.manualExposureNs, config.manualIso,
            config.manualFocusDistance, config.exposureCompensation, config.useHeic,
            config.sessionOperationMode,
        ).joinToString("|")
        if (bindKey == lastBindKey && lastBindSucceeded) {
            VerboseLog.i(TAG, "bind skipped (config unchanged): $bindKey")
            runOnUiThread { updateEisBadge(decision) }
            return
        }
        lastBindKey = bindKey
        lastBindSucceeded = false
        stopSoftwareEis()
        try {
            VerboseLog.i(TAG, "bind start key=$bindKey")
            core.bind(
            lifecycleOwner = this,
            previewView = previewView,
            config = config,
            onReady = {
                VerboseLog.i(TAG, "bind ready key=$bindKey")
                lastBindSucceeded = true
                // Camera2 callbacks arrive on the camera thread; hop for UI.
                runOnUiThread {
                    if (currentMode == CameraMode.SUPERMOON) {
                        core.setZoom(10f)
                        VerboseLog.i("AdbControl", "SuperMoon zoom preset 10x (HAL max)")
                    }
                    updateEisBadge(decision)
                    if (decision.path == EisNegotiator.Path.SOFTWARE_FALLBACK && eisToggle.isChecked) {
                        startSoftwareEis()
                    }
                }
            },
            onError = { Log.e(TAG, "bind failed", it) },
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "bind denied", e)
        }
    }

    private fun onModeChanged() {
        stopTimelapse()
        shutterButton.text = when (currentMode) {
            CameraMode.VIDEO, CameraMode.SLOW_MOTION -> "REC"
            CameraMode.TIMELAPSE -> "TL"
            else -> "●"
        }
        scheduleBind()
    }

    // -- manual controls -----------------------------------------------------

    private fun selectedIso(): Int {
        val caps = currentCaps()
        val range = caps?.isoRange
        val allowed = isoSteps.filter { range == null || it in range }
        return allowed.getOrElse(isoSeek.progress * allowed.size / 100) { allowed.lastOrNull() ?: 100 }
    }

    private fun selectedExposureNs(): Long {
        val caps = currentCaps()
        val range = caps?.exposureTimeRangeNs
        val allowed = shutterStepsSec.filter { sec ->
            range == null || (sec * 1e9).toLong() in range
        }
        val sec = allowed.getOrElse(shutterSeek.progress * allowed.size / 100) { allowed.lastOrNull() ?: 0.016 }
        return (sec * 1e9).toLong()
    }

    private fun updateManualLabels() {
        val caps = currentCaps() ?: return
        if (!caps.manualSensorControl) {
            isoLabel.text = "Manual sensor control not advertised on this HAL"
            shutterLabel.text = ""
            return
        }
        isoLabel.text = "ISO ${selectedIso()}"
        shutterLabel.text = "Shutter ${"%.3f".format(selectedExposureNs() / 1e9)} s"
        focusLabel.text = if (focusSeek.progress == 0) "Focus: AF" else "Focus: ${"%.1f".format(focusSeek.progress / 10f)} diopters"
    }

    // -- shutter actions -----------------------------------------------------

    private fun onShutter() {
        VerboseLog.i(TAG, "shutter mode=$currentMode")
        when (currentMode) {
            CameraMode.TIMEFREEZE -> toggleFreeze()
            CameraMode.BARCODE -> Toast.makeText(this, "Scan mode: point at a code (live)", Toast.LENGTH_SHORT).show()
            CameraMode.CLONE -> captureClone()
            CameraMode.VIDEO -> toggleRecording()
            CameraMode.SLOW_MOTION -> {
                val caps = currentCaps()
                if (caps != null && !caps.supportsHighSpeedVideo) {
                    Toast.makeText(
                        this,
                        "High-speed (HSR/HFR) video not advertised on this HAL; recording standard video",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                toggleRecording()
            }
            CameraMode.TIMELAPSE -> toggleTimelapse()
            CameraMode.PANORAMA -> capturePanorama()
            else -> capturePhoto()
        }
    }

    private var teleRunnable: Runnable? = null

    private fun setTeleprompter(on: Boolean, text: String? = null) {
        if (text != null) teleTextView.text = text
        if (teleTextView.text.isNullOrEmpty()) {
            teleTextView.text = "Welcome to MiCam Lisa. This is teleprompter text. " +
                "It scrolls while you record. Replace it any time via adb: " +
                "am start --es cmd tele --es teleText 'your script'"
        }
        teleTextView.visibility = if (on) View.VISIBLE else View.GONE
        teleRunnable?.let { bindHandler.removeCallbacks(it) }
        teleRunnable = null
        if (on) {
            teleTextView.translationY = 0f
            val r = object : Runnable {
                override fun run() {
                    teleTextView.translationY -= 2f
                    val limit = -(teleTextView.height.coerceAtLeast(1) +
                        teleTextView.textSize.toInt())
                    // Scroll within the overlay height; reset at the script end.
                    if (teleTextView.translationY < limit) teleTextView.translationY = 0f
                    bindHandler.postDelayed(this, 50)
                }
            }
            teleRunnable = r
            bindHandler.post(r)
        }
        VerboseLog.i("AdbControl", "teleprompter=${if (on) "on" else "off"}")
    }

    private fun capturePhoto() {
        val dir = File(cacheDir, "micam").apply { mkdirs() }
        if (motionToggle.isChecked && currentMode == CameraMode.PHOTO) {
            captureMotionPhoto(dir)
            return
        }
        if (hdrToggle.isChecked) {
            core.takeHdrBracket(dir, "IMG_${timestamp()}") { saved ->
                if (saved != null) publishImage(saved)
                else Toast.makeText(this, "HDR capture failed (see logcat CameraCore)", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (currentMode == CameraMode.NIGHT) {
            core.takeNightStack(12, dir, "IMG_${timestamp()}") { saved ->
                if (saved != null) publishImage(saved)
                else Toast.makeText(this, "Night stack failed (see logcat CameraCore)", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val file = File(dir, "IMG_${timestamp()}" + if (heicToggle.isChecked) ".heic" else ".jpg")
        val watermark = if (watermarkToggle.isChecked) watermarkLines() else emptyList()
        val burstCount = burstSpinner.selectedItem?.toString()?.toIntOrNull() ?: 1
        if (burstCount > 1) {
            core.takeBurst(burstCount, dir, "IMG_${timestamp()}") { saved ->
                if (saved != null) {
                    if (currentFilter != ColorFilter.NONE) {
                        PostProcess.applyColorFilter(saved, currentFilter)
                    }
                    if (docMode != 0) {
                        if (docMode == 2) {
                            PostProcess.warpDocument(saved, threshold = 128)
                        } else {
                            PostProcess.applyDocumentEnhance(saved, threshold = null)
                        }
                    }
                    publishImage(saved)
                }
            }
            return
        }
        core.takePhoto(
            file = file,
            watermarkLines = watermark,
            portraitBlur = currentMode == CameraMode.PORTRAIT,
            colorFilter = currentFilter,
        ) { saved ->
            if (saved != null && docMode != 0) {
                if (docMode == 2) {
                    PostProcess.warpDocument(saved, threshold = 128)
                } else {
                    PostProcess.applyDocumentEnhance(saved, threshold = null)
                }
            }
            if (saved != null && beautyToggle.isChecked) {
                lastFace?.let { f -> PostProcess.applyBeautySmooth(saved, f[0], f[1], f[2], f[3]) }
            }
            if (saved != null) publishImage(saved)
            else Toast.makeText(this, "Capture failed (see logcat CameraCore)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleRecording() {
        if (core.isRecording) {
            core.stopRecording()
            shutterButton.text = "REC"
            if (eisDecision?.path == EisNegotiator.Path.SOFTWARE_FALLBACK) {
                // Keep SW EIS running for preview; it also stops on pause/unbind.
            }
            return
        }
        val dir = File(cacheDir, "micam").apply { mkdirs() }
        val file = File(dir, "VID_${timestamp()}.mp4")
        val onFinished: () -> Unit = {
            ambiRunnable?.let { bindHandler.removeCallbacks(it) }
            ambiRunnable = null
            core.setExposureCompensationSteps(0)
            runOnUiThread {
                shutterButton.text = "REC"
                val uri = MediaStoreSaver.saveVideo(this, file, file.name)
                if (uri != null) onPublished(uri)
                else Toast.makeText(this, "Video saved to app cache (MediaStore failed)", Toast.LENGTH_LONG).show()
            }
        }
        if (dollyToggle.isChecked) {
            core.startRecordingDolly(file, withAudio = true, onFinished = onFinished)
        } else {
            core.startRecording(file, withAudio = true, onFinished = onFinished)
        }
        shutterButton.text = "■"
        if (ambiToggle.isChecked) {
            // Stock Ambilight pulses AE/ISO (ambi_ev_/ambi_iso_ params), it does
            // not blink the torch: cycle EV compensation -1..+1 during record.
            var ev = -1
            val r = object : Runnable {
                override fun run() {
                    core.setExposureCompensationSteps(ev)
                    ev = (ev + 1) % 3 - 1 // -1 -> 0 -> +1 -> -1
                    bindHandler.postDelayed(this, 600)
                }
            }
            ambiRunnable = r
            bindHandler.post(r)
        }
    }

    private fun toggleTimelapse() {
        if (timelapseActive) {
            stopTimelapse()
            return
        }
        timelapseActive = true
        shutterButton.text = "■"
        val dir = File(cacheDir, "micam/timelapse_${timestamp()}").apply { mkdirs() }
        timelapseFrames.clear()
        core.startTimelapse(intervalMs = 1000, dir = dir, prefix = "TL") { saved ->
            if (saved != null) {
                timelapseFrames.add(saved)
                publishImage(saved)
            }
        }
        Toast.makeText(this, "Time-lapse running (1 fps) — tap again to stop", Toast.LENGTH_SHORT).show()
    }

    private fun stopTimelapse() {
        if (!timelapseActive) return
        timelapseActive = false
        core.stopTimelapse()
        shutterButton.text = "●"
        if (timelapseFrames.size >= 2) {
            val out = File(cacheDir, "micam/VID_${timestamp()}_timelapse.mp4")
            val frames = timelapseFrames.toList()
            timelapseFrames.clear()
            core.muxTimelapseAsync(frames, out) { muxed ->
                if (muxed != null) {
                    val uri = MediaStoreSaver.saveVideo(this, muxed, muxed.name)
                    if (uri != null) onPublished(uri)
                    VerboseLog.i("AdbControl", "timelapse muxed -> ${muxed.name} (${muxed.length()}B, ${frames.size} frames)")
                } else {
                    Log.w("AdbControl", "timelapse mux failed (${frames.size} frames kept as stills)")
                }
            }
        }
    }

    private fun captureMotionPhoto(dir: File) {
        val clip = File(dir, "MOTION_${timestamp()}.mp4")
        val still = File(dir, "IMG_${timestamp()}.jpg")
        core.startRecording(clip, withAudio = false) {
            Log.i("AdbControl", "motion clip saved ${clip.length()}B at ${clip.absolutePath}")
        }
        core.takePhoto(still) { saved ->
            if (saved != null) publishImage(saved)
        }
        bindHandler.postDelayed({
            if (core.isRecording) core.stopRecording()
        }, 1800)
    }

    /**
     * TimeFreeze (FenShenCam) remake: record a clip, tap again to freeze —
     * extracts the freeze frame (0.5 s before tap) as a still and keeps the
     * clip. Stock editor (scrub/adjust/play) is a fuller UI; documented delta.
     */
    private fun toggleFreeze() {
        if (freezeClip == null) {
            val dir = File(cacheDir, "micam").apply { mkdirs() }
            val clip = File(dir, "FREEZE_${timestamp()}.mp4")
            freezeClip = clip
            core.startRecording(clip, withAudio = false) {
                Log.i("AdbControl", "freeze clip done ${clip.length()}B")
            }
            shutterButton.text = "■"
            Toast.makeText(this, "Freeze: tap again to freeze a frame", Toast.LENGTH_SHORT).show()
        } else {
            val clip = freezeClip!!
            freezeClip = null
            shutterButton.text = "●"
            core.stopRecording()
            bindHandler.postDelayed({
                val still = File(cacheDir, "micam/IMG_${timestamp()}_freeze.jpg")
                val retriever = android.media.MediaMetadataRetriever()
                val ok = runCatching {
                    retriever.setDataSource(clip.absolutePath)
                    val durUs = retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_DURATION,
                    )?.toLongOrNull() ?: 0L
                    val targetUs = ((durUs - 500).coerceAtLeast(0)) * 1000L
                    val frame = retriever.getFrameAtTime(targetUs)
                    retriever.release()
                    frame != null && frame.compress(
                        android.graphics.Bitmap.CompressFormat.JPEG, 92,
                        still.outputStream(),
                    ).also { frame.recycle() }
                }.getOrDefault(false)
                Log.i("AdbControl", "freeze frame ok=$ok -> ${still.absolutePath}")
                if (ok) publishImage(still)
            }, 600)
        }
    }

    private fun captureClone() {
        val dir = File(cacheDir, "micam").apply { mkdirs() }
        if (clonePlate == null) {
            val plate = File(dir, "clone_plate.jpg")
            core.takePhoto(plate) { saved ->
                if (saved != null) {
                    clonePlate = saved
                    Toast.makeText(this, "Clone plate captured — now step in and tap again", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        val subject = File(dir, "clone_subject.jpg")
        val plate = clonePlate!!
        core.takePhoto(subject) { saved ->
            if (saved != null) {
                val out = File(dir, "IMG_${timestamp()}_clone.jpg")
                val ok = PostProcess.cloneCompositeFiles(plate, saved, out)
                if (ok) publishImage(out)
                else Toast.makeText(this, "Clone composite failed — keep camera still", Toast.LENGTH_LONG).show()
            }
            clonePlate = null
        }
    }

    private fun capturePanorama() {
        val dir = File(cacheDir, "micam").apply { mkdirs() }
        Toast.makeText(this, "Panorama: hold steady, capturing 4 frames…", Toast.LENGTH_LONG).show()
        core.capturePanoramaFrames(
            frameCount = 4, dir = dir, prefix = "PANO_${timestamp()}",
            onProgress = { done, total -> eisBadge.text = "Pano $done/$total" },
        ) { frames ->
            panoramaFrames = frames
            val out = File(dir, "PANO_${timestamp()}_stitched.jpg")
            val ok = PostProcess.stitchHorizontal(frames, out)
            if (ok) publishImage(out)
            else Toast.makeText(this, "Panorama stitch failed (experimental naive stitcher)", Toast.LENGTH_LONG).show()
            bindCurrent()
        }
    }

    // -- publishing ----------------------------------------------------------

    private fun publishImage(file: File) {
        val uri = MediaStoreSaver.saveImage(this, file, file.name)
        if (uri != null) onPublished(uri)
        else Toast.makeText(this, "Saved to app cache (MediaStore failed): ${file.name}", Toast.LENGTH_LONG).show()
    }

    private fun onPublished(uri: Uri) {
        lastSavedUri = uri
        runOnUiThread {
            thumbnail.setImageURI(uri)
            Toast.makeText(this, "Saved to DCIM/MiCamLisa", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openLastCapture() {
        val uri = lastSavedUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, contentResolver.getType(uri) ?: "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
    }

    // -- EIS -----------------------------------------------------------------

    private fun updateEisBadge(decision: EisNegotiator.Decision) {
        val label = when (decision.path) {
            EisNegotiator.Path.HARDWARE_ON -> "HW EIS ON"
            EisNegotiator.Path.HARDWARE_PREVIEW -> "HW PREVIEW EIS"
            EisNegotiator.Path.SOFTWARE_FALLBACK ->
                if (forceSwLevel >= 2) "SW OIS-emu (Steady PRO)" else "SW EIS (fallback)"
            EisNegotiator.Path.UNAVAILABLE -> "EIS OFF"
        }
        eisBadge.text = "$label · ${decision.reason}"
        VerboseLog.i("EisEngine", "decision=$decision")
    }

    private fun startSoftwareEis() {
        val logDir = File(filesDir, "eis_logs").apply { mkdirs() }
        val csv = File(logDir, "sw-eis-${timestamp()}.csv")
        var lastCropMs = 0L
        val swAlpha = if (forceSwLevel >= 2) 0.18 else 0.02
        val swMaxComp = if (forceSwLevel >= 2) 0.09 else 0.06
        eisController = SoftwareEisController(
            this,
            onCompensation = { sample ->
            val now = System.currentTimeMillis()
            if (now - lastCropMs > 100) {
                lastCropMs = now
                // Recorded-stream stabilization (crop region); ±1 = full range.
                core.setCropOffset(
                    (sample.yawRad / swMaxComp).toFloat().coerceIn(-1f, 1f),
                    (sample.pitchRad / swMaxComp).toFloat().coerceIn(-1f, 1f),
                )
            }
            // Preview compensation: translate the viewfinder by the residual
            // jitter. Small, clamped angles (see eis-engine EisMath).
            val scale = previewView.width.coerceAtLeast(1) / 3.0
            previewView.translationX = (sample.yawRad * scale).toFloat()
            previewView.translationY = (sample.pitchRad * scale).toFloat()
            previewView.rotation = (sample.rollRad * 180.0 / Math.PI).toFloat()
            },
            alpha = swAlpha,
            maxCompensationRad = swMaxComp,
        ).also { it.verboseEnabled = VerboseLog.enabled; it.start(csv) }
        if (eisController?.isAvailable != true) {
            eisBadge.text = "EIS unavailable (no gyro sensor)"
        }
    }

    private fun stopSoftwareEis() {
        core.setCropOffset(0f, 0f)
        eisController?.stop()
        eisController = null
        previewView.translationX = 0f
        previewView.translationY = 0f
        previewView.rotation = 0f
    }

    // -- voice shutter ---------------------------------------------------------

    private fun startVoiceShutter() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognizer unavailable on this ROM", Toast.LENGTH_LONG).show()
            voiceToggle.isChecked = false
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (texts.orEmpty().any { it.contains("cheese", true) || it.contains("capture", true) }) {
                        onShutter()
                    }
                    if (voiceToggle.isChecked) startListening(intent())
                }
                override fun onError(error: Int) {
                    if (voiceToggle.isChecked) startListening(intent())
                }
                override fun onReadyForSpeech(p: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rms: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partial: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            startListening(intent())
        }
    }

    private fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
    }

    // -- capabilities dialog ---------------------------------------------------

    private fun showCapabilitiesDialog() {
        val dump = buildString {
            append("MiCam Lisa HAL probe (${Build.MODEL})\n\n")
            capsByRole.values.forEach { append(it.toString()).append("\n\n") }
            append("EIS decision: ${eisDecision?.toString() ?: "n/a"}\n")
            append("Expected (device-lisa-config): ${LisaCameraConfig.Expectation.mainMp}MP main, " +
                "OIS hw=${LisaCameraConfig.Expectation.oisHardwarePresent}, " +
                "SuperEIS public=${LisaCameraConfig.Expectation.superEisPubliclySelectable}\n")
        }
        AlertDialog.Builder(this)
            .setTitle("HAL capabilities")
            .setMessage(dump)
            .setPositiveButton("Save dump") { _, _ ->
                val file = File(filesDir, "hal-dump-${timestamp()}.txt")
                file.writeText(dump)
                Toast.makeText(this, "Saved ${file.absolutePath}", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // -- helpers ---------------------------------------------------------------

    private fun watermarkLines(): List<String> = listOf(
        "MiCam Lisa · ${Build.MODEL}",
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()),
    )

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private companion object {
        const val TAG = "MiCamLisa"
        const val REQ_PERMISSIONS = 42
    }
}
