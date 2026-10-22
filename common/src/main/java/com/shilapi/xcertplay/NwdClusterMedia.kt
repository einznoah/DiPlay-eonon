package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.media.CarPlayNowPlaying

/**
 * CarPlay music on the instrument cluster of NWD head units with a Raise Volkswagen CAN box.
 *
 * The head unit's CAN service ([CAN_PACKAGE]) reports a foreign player as source "OTHER" and leaves
 * the last track on the cluster. Its `action_can_tx` receiver writes a frame given as hex text to the
 * CAN box, so DiPlay sends the Raise source (0xC0) and media (0xC3) frames itself. The media frame
 * holds a track number and a time, no text: the cluster shows "IPOD", a track count and the position.
 * Confirmed on an Eonon unit (DQ2611S, CanAllInOne 1.0008) in a Passat B6 with the red MFA+.
 */
internal object NwdClusterMedia {
    const val CAN_PACKAGE = "com.nwd.can.setting"
    private const val ACTION_CAN_TX = "action_can_tx"
    private const val EXTRA_FRAME = "byte"
    private const val TAG = "DiPlay-NwdCluster"
    private const val TICK_MILLIS = 1_000L

    private val handler = Handler(Looper.getMainLooper())
    private val state = NwdClusterMediaState()
    private var appContext: Context? = null
    private var nowPlaying = CarPlayNowPlaying()
    private var elapsedUpdatedAt = 0L
    private val tick = Runnable { synchronized(this) { publishLocked() } }

    fun available(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(CAN_PACKAGE, 0) }.isSuccess

    /** The iPhone's retained playback state changed. */
    @Synchronized
    fun onNowPlaying(context: Context?, update: CarPlayNowPlaying) {
        appContext = context?.applicationContext ?: appContext
        if (nowPlaying.elapsedMillis != update.elapsedMillis || nowPlaying.playing != update.playing) {
            elapsedUpdatedAt = SystemClock.elapsedRealtime()
        }
        nowPlaying = update
        publishLocked()
    }

    /** The driver switched the setting: show the playing track, or give the cluster back, now. */
    @Synchronized
    fun onSettingChanged() = publishLocked()

    /** The CarPlay session ended: the cluster gets the head unit's own source label back. */
    @Synchronized
    fun clear() {
        handler.removeCallbacks(tick)
        nowPlaying = CarPlayNowPlaying()
        send(state.clear())
    }

    private fun publishLocked() {
        handler.removeCallbacks(tick)
        val context = appContext ?: return
        if (!AirPlayPersistence.loadNwdClusterMedia(context)) {
            send(state.clear())
            return
        }
        val now = SystemClock.elapsedRealtime()
        // The iPhone reports the position on play, pause and seek; in between it runs on this clock.
        val position = nowPlaying.elapsedMillis?.let { if (nowPlaying.playing) it + (now - elapsedUpdatedAt) else it }
        send(state.update(nowPlaying, position, now))
        if (nowPlaying.playing) handler.postDelayed(tick, TICK_MILLIS)
    }

    private fun send(frames: List<String>) {
        val context = appContext ?: return
        for (frame in frames) {
            runCatching {
                context.sendBroadcast(Intent(ACTION_CAN_TX).setPackage(CAN_PACKAGE).putExtra(EXTRA_FRAME, frame))
            }.onFailure { Log.w(TAG, "frame not sent: ${it.javaClass.simpleName}") }
        }
    }
}

/** Which Raise frames the cluster needs next; kept apart from Android so it can be tested. */
internal class NwdClusterMediaState {
    private var identity: List<String?>? = null
    private var track = 0
    private var shown: Triple<Int, Int, Int>? = null
    private var sourceSentAt: Long? = null

    /** Frames as hex text for [info] at [positionMillis]; [nowMillis] is a monotonic clock. */
    fun update(info: CarPlayNowPlaying, positionMillis: Long?, nowMillis: Long): List<String> {
        if (info.title == null && info.elapsedMillis == null) return emptyList()
        val next = listOf(info.title, info.artist, info.album)
        if (next != identity) {
            identity = next
            track = track % MAX_TRACK + 1
        }
        // A paused iPhone leaves the car's own sources alone; the last track stays on the cluster.
        if (!info.playing) return emptyList()
        val frames = ArrayList<String>(2)
        val sourceAt = sourceSentAt
        // The CAN service sends "OTHER" again whenever the head unit changes its source.
        if (sourceAt == null || nowMillis - sourceAt >= SOURCE_REPEAT_MILLIS) {
            frames += frame(SOURCE, SOURCE_IPOD, DISPLAY_TRACK)
            sourceSentAt = nowMillis
            shown = null
        }
        val seconds = ((positionMillis ?: 0L).coerceAtLeast(0L) / 1_000L)
        val display = Triple(track, (seconds / 60).coerceAtMost(MAX_MINUTES).toInt(), (seconds % 60).toInt())
        if (display != shown) {
            frames += frame(MEDIA, 1, display.first, 0, 0, display.second, display.third)
            shown = display
        }
        return frames
    }

    /** The frame that ends DiPlay's display, or nothing when it never showed one. */
    fun clear(): List<String> {
        val active = sourceSentAt != null
        identity = null
        track = 0
        shown = null
        sourceSentAt = null
        return if (active) listOf(frame(SOURCE, SOURCE_OTHER, DISPLAY_OTHER)) else emptyList()
    }

    companion object {
        private const val HEADER = 0x2E
        private const val SOURCE = 0xC0
        private const val MEDIA = 0xC3
        private const val SOURCE_IPOD = 0x06
        private const val SOURCE_OTHER = 0x0C
        /** Second source byte: 0x10 shows track and time, 0x30 shows "OthersMedia". */
        private const val DISPLAY_TRACK = 0x10
        private const val DISPLAY_OTHER = 0x30
        private const val MAX_TRACK = 99
        private const val MAX_MINUTES = 99L
        private const val SOURCE_REPEAT_MILLIS = 10_000L

        /** Raise frame: header, type, length, data, then the inverted sum of type, length and data. */
        fun frame(type: Int, vararg data: Int): String {
            val checksum = (type + data.size + data.sum()).inv() and 0xFF
            return (listOf(HEADER, type, data.size) + data.toList() + checksum)
                .joinToString("") { "%02X".format(it and 0xFF) }
        }
    }
}
