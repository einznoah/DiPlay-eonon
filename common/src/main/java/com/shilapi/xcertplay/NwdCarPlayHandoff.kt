package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Tells NWD head units that CarPlay runs, the way their factory ZLink app does.
 *
 * These head units keep the iPhone connected to their own Bluetooth module during CarPlay. When
 * the MCU marks Bluetooth music as interrupted, the head unit's phone app sends an AVRCP pause, and
 * the iPhone pauses CarPlay music with it. The Bluetooth service ([BT_PACKAGE]) listens for ZLink's
 * [ACTION] broadcast: `CONNECTED` disconnects HFP, A2DP, HID and SPP and marks CarPlay as the
 * active phone link; `DISCONNECT` clears that mark. Confirmed from a shell on an Eonon unit
 * (DQ2611S, BC03BTService) in October 2026: the pauses stopped and the head unit paused its own
 * USB music when CarPlay connected.
 */
internal object NwdCarPlayHandoff {
    const val BT_PACKAGE = "com.bt.bc03"
    private const val ACTION = "com.zjinnova.zlink"
    private const val TAG = "DiPlay-NwdHandoff"

    /** A short reconnect keeps Bluetooth off, so the iPhone does not switch its audio back and forth. */
    private const val END_GRACE_MILLIS = 15_000L

    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var session: NwdCarPlayLink? = null
    private val settle = Runnable { synchronized(this) { reconcileLocked() } }

    fun available(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(BT_PACKAGE, 0) }.isSuccess

    /**
     * DiPlay started. A process that ended during CarPlay leaves the head unit with Bluetooth off;
     * give it back unless a new session starts within the grace period.
     */
    @Synchronized
    fun recover(context: Context) {
        appContext = context.applicationContext
        if (session == null && AirPlayPersistence.loadNwdCarPlayReported(context) != null) schedule()
    }

    @Synchronized
    fun onSessionActive(context: Context, wireless: Boolean) {
        appContext = context.applicationContext
        session = if (wireless) NwdCarPlayLink.WIRELESS else NwdCarPlayLink.WIRED
        handler.removeCallbacks(settle)
        reconcileLocked()
    }

    /** The session ended and DiPlay reconnects; Bluetooth returns only if no session follows. */
    @Synchronized
    fun onSessionEnded() {
        session = null
        schedule()
    }

    /** CarPlay stops and the process may end with it, so a delayed signal would never be sent. */
    @Synchronized
    fun onStopped() {
        session = null
        handler.removeCallbacks(settle)
        reconcileLocked()
    }

    /** The driver switched the setting: apply it to the running session now. */
    @Synchronized
    fun onSettingChanged(context: Context) {
        appContext = context.applicationContext
        handler.removeCallbacks(settle)
        reconcileLocked()
    }

    private fun schedule() {
        handler.removeCallbacks(settle)
        handler.postDelayed(settle, END_GRACE_MILLIS)
    }

    private fun reconcileLocked() {
        val context = appContext ?: return
        val reported = NwdCarPlayLink.fromKey(AirPlayPersistence.loadNwdCarPlayReported(context))
        val signal = nwdCarPlaySignal(AirPlayPersistence.loadNwdCarPlayHandoff(context), session, reported) ?: return
        val sent = runCatching {
            context.sendBroadcast(
                Intent(ACTION)
                    .putExtra("status", signal.status)
                    .putExtra("phoneMode", signal.link.phoneMode)
                    .putExtra("phoneType", "iphone"),
            )
        }.onFailure { Log.w(TAG, "signal not sent: ${it.javaClass.simpleName}") }.isSuccess
        if (!sent) return
        Log.i(TAG, "head unit told status=${signal.status} mode=${signal.link.phoneMode}")
        AirPlayPersistence.saveNwdCarPlayReported(context, if (signal.connected) signal.link.key else null)
    }
}

internal enum class NwdCarPlayLink(val key: String, val phoneMode: String) {
    WIRED("wired", "carplay_wired"),
    WIRELESS("wireless", "carplay_wireless");

    companion object {
        fun fromKey(key: String?): NwdCarPlayLink? = entries.firstOrNull { it.key == key }
    }
}

internal data class NwdCarPlaySignal(val connected: Boolean, val link: NwdCarPlayLink) {
    val status: String get() = if (connected) "CONNECTED" else "DISCONNECT"
}

/**
 * The broadcast that brings the head unit from what it was last told ([reported]) to the wanted
 * state, or null when it already matches. Without the setting the head unit keeps its Bluetooth.
 */
internal fun nwdCarPlaySignal(enabled: Boolean, session: NwdCarPlayLink?, reported: NwdCarPlayLink?): NwdCarPlaySignal? {
    val wanted = if (enabled) session else null
    return when {
        wanted == reported -> null
        wanted != null -> NwdCarPlaySignal(connected = true, link = wanted)
        else -> NwdCarPlaySignal(connected = false, link = reported!!)
    }
}
