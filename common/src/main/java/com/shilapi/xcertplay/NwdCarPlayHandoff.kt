package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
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

    /** Settings.System key in which the head unit's Bluetooth service reports a connected phone ("1"). */
    private const val PHONE_CONNECTED_KEY = "bt_is_connect"
    private const val RELEASE_TIMEOUT_MILLIS = 3_000L
    private const val RELEASE_POLL_MILLIS = 100L

    /** After the phone link drops, the module still closes its profile channels for a moment. */
    private const val RELEASE_SETTLE_MILLIS = 500L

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

    /**
     * DiPlay is about to ask the head unit's Goodocom module for the iPhone's iAP2 channel.
     *
     * The head unit's own Bluetooth service reconnects the iPhone and downloads its phone book
     * whenever the phone comes back. A service search for the iAP2 channel that overlaps this
     * left an Eonon unit (DQ2611S, GBTS_AG440) unable to search any service until its Bluetooth
     * service restarted: every later wireless attempt failed, and so did the head unit's own phone
     * book download. With the setting on, the head unit releases the iPhone here, before the
     * request, rather than when the session is active, and DiPlay waits until the phone link has
     * dropped. No serial channel is open yet, so the release cannot cut iAP2. Runs on the
     * connection thread and blocks for up to [RELEASE_TIMEOUT_MILLIS] plus a short settle.
     */
    fun releaseBeforeBluetoothBootstrap(context: Context) {
        val resolver = context.applicationContext.contentResolver
        val phoneConnected = { runCatching { Settings.System.getString(resolver, PHONE_CONNECTED_KEY) }.getOrNull() == "1" }
        val wasConnected = phoneConnected()
        val sent = synchronized(this) {
            appContext = context.applicationContext
            if (!AirPlayPersistence.loadNwdCarPlayHandoff(context)) return
            session = NwdCarPlayLink.WIRELESS
            handler.removeCallbacks(settle)
            // Sent even when already reported: the head unit may have taken the phone back meanwhile.
            sendLocked(context, NwdCarPlaySignal(connected = true, link = NwdCarPlayLink.WIRELESS))
        }
        if (!sent || !wasConnected) return
        val released = awaitPhoneReleased(
            phoneConnected = phoneConnected,
            timeoutMillis = RELEASE_TIMEOUT_MILLIS,
            pollMillis = RELEASE_POLL_MILLIS,
            now = SystemClock::elapsedRealtime,
            sleep = Thread::sleep,
        )
        Log.i(TAG, "head unit released the iPhone before the Bluetooth bootstrap: $released")
        if (released) Thread.sleep(RELEASE_SETTLE_MILLIS)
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
        sendLocked(context, signal)
    }

    private fun sendLocked(context: Context, signal: NwdCarPlaySignal): Boolean {
        val sent = runCatching {
            context.sendBroadcast(
                Intent(ACTION)
                    .putExtra("status", signal.status)
                    .putExtra("phoneMode", signal.link.phoneMode)
                    .putExtra("phoneType", "iphone"),
            )
        }.onFailure { Log.w(TAG, "signal not sent: ${it.javaClass.simpleName}") }.isSuccess
        if (!sent) return false
        Log.i(TAG, "head unit told status=${signal.status} mode=${signal.link.phoneMode}")
        AirPlayPersistence.saveNwdCarPlayReported(context, if (signal.connected) signal.link.key else null)
        return true
    }
}

/**
 * Waits until the head unit reports no connected phone. Returns false when the phone is still
 * connected after [timeoutMillis]; the caller then goes on, as it did before this wait existed.
 */
internal fun awaitPhoneReleased(
    phoneConnected: () -> Boolean,
    timeoutMillis: Long,
    pollMillis: Long,
    now: () -> Long,
    sleep: (Long) -> Unit,
): Boolean {
    val deadline = now() + timeoutMillis
    while (phoneConnected()) {
        if (now() >= deadline) return false
        sleep(pollMillis)
    }
    return true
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
