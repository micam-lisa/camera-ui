package org.micam.lisa.camera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import org.micam.lisa.core.VerboseLog

/**
 * adb command surface for MiCam Lisa (no touch input required).
 *
 * Two equivalent entry points, both funnel into [ControlBus]:
 *
 * 1. Activity extras (works cold, via shell-privileged start):
 *      adb shell am start -n org.micam.lisa.camera/.MainActivity --es cmd capture
 * 2. Broadcast (works while the app is running):
 *      adb shell am broadcast -a org.micam.lisa.camera.CAPTURE
 *
 * Commands (extra `cmd` / broadcast action suffix):
 *  - capture        take a still in the current mode/settings
 *  - video          toggle video recording
 *  - mode           set mode (`--es mode VIDEO|PHOTO|PORTRAIT|NIGHT|PRO|SLOW_MOTION|TIMELAPSE|PANORAMA|BARCODE|CLONE`)
 *  - eis            set EIS toggle (`--ez on true|false`)
 *  - torch          set torch toggle (`--ez on true|false`)
 *  - filter         cycle colour filter
 *  - doc            cycle doc mode (Off/Enhance/Binary)
 *  - status         log state (mode, EIS decision, recording, caps, toggles)
 *  - quit           finish the activity
 *  - toggles        per-switch cmds (same intent name, `--ez on true|false`
 *                   or flip when omitted): motion, ambilight, ai, nightvid,
 *                   provid, heic, gesture, hdr, smile, beauty, autozoom,
 *                   dolly, watermark, voice, tele; plus sw/verbose/lens/gesture
 *
 * When the activity is not yet created, commands queue in [ControlBus] and
 * drain on start. Extras are forwarded verbatim from either entry point.
 * Helper script: scripts/adb-control.sh
 */
object ControlBus {
    private var activity: MainActivity? = null
    private val pending = ArrayDeque<Bundle>()

    @Synchronized
    fun attach(activity: MainActivity) {
        this.activity = activity
    }

    @Synchronized
    fun detach(activity: MainActivity) {
        if (this.activity === activity) this.activity = null
    }

    @Synchronized
    fun dispatch(extras: Bundle) {
        val cmd = extras.getString("cmd") ?: "status"
        val target = activity
        if (target != null) {
            target.handleControl(extras)
        } else {
            pending.addLast(Bundle(extras))
            VerboseLog.i(TAG, "queued cmd=$cmd (activity not running)")
        }
    }

    @Synchronized
    fun drainPending(activity: MainActivity) {
        while (pending.isNotEmpty()) {
            val extras = pending.removeFirst()
            VerboseLog.i(TAG, "draining queued cmd=${extras.getString("cmd")}")
            activity.handleControl(extras)
        }
    }

    private const val TAG = "AdbControl"
}

/** Broadcast entry point; forwards extras to [ControlBus] / the activity. */
class AdbControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val extras = Bundle(intent.extras ?: Bundle())
        val action = intent.action ?: ""
        // Map action suffix to cmd when no explicit cmd extra is present.
        if (!extras.containsKey("cmd")) {
            extras.putString("cmd", action.substringAfterLast('.', "status").lowercase())
        }
        VerboseLog.i(TAG, "received action=$action cmd=${extras.getString("cmd")}")
        ControlBus.dispatch(extras)
        // Best-effort bring-forward when the activity exists in background;
        // BAL restrictions may defer this — queued commands drain on next start.
        runCatching {
            val launch = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtras(extras)
            }
            context.startActivity(launch)
        }.onFailure { Log.w(TAG, "bring-forward deferred: ${it.message}") }
    }

    private companion object { const val TAG = "AdbControl" }
}
