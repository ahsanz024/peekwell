package com.bytefoss.peekwell

import android.app.Application
import android.util.Log

/**
 * Keeps one camera's bad stream from taking alerts down with it. Media3 1.4.1's RTSP client throws on its own player
 * thread when a camera sends a message it can't parse (seen once from a C320WS: IllegalArgumentException in
 * RtspMessageUtil.parseRequest). Uncaught, that kills the whole app, the alert watcher included. Caught here, only
 * that player's video stops; the next popup, or opening the screen again, starts a fresh one.
 */
class CamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            if (thread.name.startsWith("ExoPlayer:")) {
                Log.e("peekwell", "video player thread died; that video stops, alerts keep running", e)
            } else {
                next?.uncaughtException(thread, e)
            }
        }
        recheckStreams()
    }

    /**
     * Once, after updating: asks each saved camera again which video to stream. Before, a camera whose smallest
     * profile was JPEG (a Tapo C510W's 640x360) was saved with that one as its sub stream, which never shows a
     * picture. A camera that doesn't answer is asked again on the next start, until every one has.
     */
    private fun recheckStreams() {
        val prefs = getSharedPreferences("cams", MODE_PRIVATE) ?: return // none in a unit test
        if (prefs.getInt(STREAMS_CHECKED, 0) >= STREAMS_VERSION) return
        Thread({
            val asked = Cam.loadCameras(this).filter { it.streamUrlSd.isNotEmpty() }
            val answered = asked.mapNotNull { cam ->
                runCatching {
                    Onvif(cam).apply { runCatching { syncClock() } }.findServiceAddresses()
                    cam
                }.onFailure { Log.w("peekwell", "couldn't recheck ${cam.host}'s streams", it) }.getOrNull()
            }
            // onto the list as it is now, in case a camera was edited meanwhile: only the stream addresses change
            synchronized(CamApp::class.java) {
                val cams = Cam.loadCameras(this)
                for (cam in cams) {
                    val fresh = answered.firstOrNull { it.host == cam.host && it.user == cam.user } ?: continue
                    cam.streamUrlHd = fresh.streamUrlHd
                    cam.streamUrlSd = fresh.streamUrlSd
                }
                Cam.saveCameras(this, cams)
            }
            if (answered.size == asked.size) prefs.edit().putInt(STREAMS_CHECKED, STREAMS_VERSION).apply()
        }, "recheck-streams").start()
    }

    private companion object {
        const val STREAMS_CHECKED = "streams_checked"
        const val STREAMS_VERSION = 1 // raised when the choice of stream changes
    }
}
