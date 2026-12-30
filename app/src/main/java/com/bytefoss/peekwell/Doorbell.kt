package com.bytefoss.peekwell

import android.util.Log
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max

/**
 * Recognises a two-note doorbell chime ("ding-dong") in 8 kHz sound: a note at dingHz, then one at dongHz soon after.
 * Level doesn't matter: each note is measured as its share of the sound above the hum (below 400 Hz), so a far-off
 * chime counts as long as it's clearer than what's around it. Two notes in this order and spacing rarely come from
 * speech, a TV or traffic.
 */
class ChimeDetector @JvmOverloads constructor(
    private val dingHz: Double = DING_HZ,
    private val dongHz: Double = DONG_HZ,
    private val rate: Int = 8_000,
) {
    private val frame = DoubleArray(FRAME)
    private var filled = 0
    private var frameIndex = 0L
    // high-pass filter state (a biquad), so fans, traffic and mains hum don't drown the notes' share
    private val b0: Double; private val b1: Double; private val b2: Double; private val a1: Double; private val a2: Double
    private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
    private var dingRun = 0      // ding frames in a row (one missed frame allowed)
    private var dingMissed = 0
    private var dingEndedAt = -1L // the last frame of a ding long enough to count; -1 when none is waiting for its dong
    private var dongFrames = 0   // dong frames since that ding
    private var lastRingAt = -1_000_000L

    /** The strongest share each note reached in the last frame (0 to 1), for logs and tuning. */
    @JvmField var dingShare = 0.0
    @JvmField var dongShare = 0.0

    init {
        val w = 2 * PI * HIGH_PASS_HZ / rate
        val alpha = kotlin.math.sin(w) / (2 * 0.7071)
        val a0 = 1 + alpha
        b0 = (1 + cos(w)) / 2 / a0; b1 = -(1 + cos(w)) / a0; b2 = b0
        a1 = -2 * cos(w) / a0; a2 = (1 - alpha) / a0
    }

    /** Takes count samples of 16-bit sound; true when a chime finished in them. */
    fun feed(samples: ShortArray, count: Int = samples.size): Boolean {
        var rang = false
        for (i in 0 until count) {
            val x0 = samples[i] / 32768.0
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x0; y2 = y1; y1 = y0
            frame[filled++] = y0
            if (filled == FRAME) {
                filled = 0
                if (onFrame()) rang = true
            }
        }
        return rang
    }

    private fun onFrame(): Boolean {
        frameIndex++
        var energy = 0.0
        for (v in frame) energy += v * v
        if (energy < MIN_ENERGY) {
            dingShare = 0.0; dongShare = 0.0
        } else {
            dingShare = shareOf(dingHz, energy)
            dongShare = shareOf(dongHz, energy)
        }
        val isDing = dingShare >= ON_SHARE
        // the dong counts while the ding still rings: a chime's bar, or a porch's echo, can carry one into the other
        val isDong = dongShare >= ON_SHARE

        if (isDing) {
            dingRun++
            dingMissed = 0
            if (dingRun >= DING_FRAMES) {
                if (dingEndedAt < 0) dongFrames = 0 // a new ding; one still ringing keeps the dong counted so far
                dingEndedAt = frameIndex
            }
        } else if (dingRun > 0 && ++dingMissed > 1) {
            dingRun = 0
        }

        if (dingEndedAt < 0) return false
        if (frameIndex - dingEndedAt > DONG_WITHIN_FRAMES) {
            dingEndedAt = -1
            return false
        }
        if (isDong) dongFrames++
        if (dongFrames < DONG_FRAMES) return false
        dingEndedAt = -1
        dongFrames = 0
        if (frameIndex - lastRingAt < QUIET_FRAMES) return false // the same ring, or a second press straight after
        lastRingAt = frameIndex
        return true
    }

    /** The note's share of the frame's sound, near freq (it may be a little off): 1 for a pure tone. */
    private fun shareOf(freq: Double, energy: Double): Double {
        var best = 0.0
        for (offset in TOLERANCE_HZ) best = max(best, goertzel(freq + offset))
        return (best * 2 / (FRAME * energy)).coerceAtMost(1.0)
    }

    private fun goertzel(freq: Double): Double {
        val c = 2 * cos(2 * PI * freq / rate)
        var s1 = 0.0
        var s2 = 0.0
        for (v in frame) {
            val s0 = v + c * s1 - s2
            s2 = s1
            s1 = s0
        }
        return s1 * s1 + s2 * s2 - c * s1 * s2
    }

    companion object {
        /** The chime this was built for: a 1087 Hz ding, then a 693 Hz dong about 0.4 s later. */
        const val DING_HZ = 1087.0
        const val DONG_HZ = 693.0
        private const val FRAME = 256                  // 32 ms at 8 kHz
        private const val HIGH_PASS_HZ = 400.0
        private val TOLERANCE_HZ = doubleArrayOf(-15.0, 0.0, 15.0)
        private const val ON_SHARE = 0.2               // a note this much of the sound counts as sounding
        private const val MIN_ENERGY = 256 * 1e-7      // quieter than this is silence: no note
        private const val DING_FRAMES = 2              // the ding sounds at least 64 ms
        private const val DONG_FRAMES = 4              // the dong sounds at least 128 ms...
        private const val DONG_WITHIN_FRAMES = 32      // ...within 1 s of the ding
        private const val QUIET_FRAMES = 94            // 3 s before another ring counts

        /** G.711 A-law (PCMA) to 16-bit. */
        @JvmStatic
        fun decodeALaw(b: Int): Short {
            val a = b xor 0x55
            val exponent = (a shr 4) and 7
            var value = (a and 0x0F) shl 4
            value = if (exponent == 0) value + 8 else (value + 0x108) shl (exponent - 1)
            return (if (a and 0x80 != 0) value else -value).toShort()
        }

        /** G.711 µ-law (PCMU) to 16-bit. */
        @JvmStatic
        fun decodeULaw(b: Int): Short {
            val u = b.inv() and 0xFF
            val exponent = (u shr 4) and 7
            val value = ((((u and 0x0F) shl 3) + 0x84) shl exponent) - 0x84
            return (if (u and 0x80 != 0) -value else value).toShort()
        }
    }
}

/**
 * Listens to one camera's microphone over RTSP, on its own thread, and tells onRing when the doorbell chimes. Asks
 * the camera for its sound only (no video), so it costs about 64 kbit/s. Reconnects when the stream drops.
 */
class DoorbellListener(private val cam: Cam, private val onRing: () -> Unit) {
    /** Why listening isn't working, and null once sound arrives again; only when that changes, on the listener's thread. */
    @JvmField var onProblem: (String?) -> Unit = {}
    /**
     * True while the listener should give the camera's stream back: this device is showing the camera itself, and the
     * camera serves only a few streams at once. Read on the listener's thread.
     */
    @JvmField var isHeld: () -> Boolean = { false }
    private var reportedProblem: String? = null
    private val thread = Thread(::listen, "doorbell-" + cam.host).apply { isDaemon = true }
    @Volatile private var stopped = false
    @Volatile private var socket: Socket? = null

    fun start() = thread.start()

    fun stop() {
        stopped = true
        runCatching { socket?.close() }
        thread.interrupt()
    }

    fun join(ms: Long): Boolean {
        runCatching { thread.join(ms) }
        return !thread.isAlive
    }

    private fun listen() {
        var backoff = 5_000L
        while (!stopped) {
            if (isHeld()) {
                pause(1_000)
                continue
            }
            try {
                val url = cam.getStreamUrl(false).let { "rtsp://" + it.substringAfter('@') } // the login goes separately
                val session = RtspAudio(url, cam.user, cam.pass)
                socket = session.socket // before connecting, so stop() can cut a slow connect short
                if (stopped) break
                session.connect()
                val detector = ChimeDetector()
                var lastLevelLog = 0L
                session.play { pcm, count ->
                    reportProblem(null)
                    backoff = 5_000L
                    if (detector.feed(pcm, count)) {
                        Log.i(TAG, "${cam.host}: doorbell")
                        onRing()
                    }
                    if (Log.isLoggable(TAG, Log.DEBUG) && System.currentTimeMillis() - lastLevelLog > 1_000) {
                        lastLevelLog = System.currentTimeMillis()
                        Log.d(TAG, "${cam.host}: ding %.2f dong %.2f".format(Locale.ROOT, detector.dingShare, detector.dongShare))
                    }
                    !stopped && !isHeld()
                }
            } catch (e: Exception) {
                if (stopped) break
                val wait = when (e) {
                    is RtspAudio.NoSound -> 600_000L.also { reportProblem(e.message) }
                    is RtspAudio.LoginRefused -> 300_000L.also { reportProblem("Doorbell can't sign in to the camera") }
                    // every stream the camera serves is taken (the Tapo app, other devices): leave them be a while
                    is RtspAudio.Busy -> 60_000L.also { reportProblem("The camera is busy with other viewers") }
                    else -> backoff.also {
                        backoff = minOf(backoff * 2, 60_000L)
                        reportProblem("Doorbell can't hear the camera")
                    }
                }
                Log.w(TAG, "${cam.host}: doorbell listening: $e, retrying in ${wait / 1000} s")
                pause(wait)
            } finally {
                runCatching { socket?.close() }
            }
        }
        Log.i(TAG, "${cam.host}: stopped listening for the doorbell")
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (ignored: InterruptedException) {
            // stop() woke us; the loop checks stopped
        }
    }

    private fun reportProblem(problem: String?) {
        if (problem == reportedProblem) return
        reportedProblem = problem
        onProblem(problem)
    }

    companion object {
        private const val TAG = "peekwell"
    }
}

/**
 * A minimal RTSP client for a camera's sound: DESCRIBE (with Basic or Digest login), SETUP of the audio track alone,
 * interleaved over the same TCP connection, then PLAY. Takes G.711 (PCMA or PCMU at 8 kHz), which Tapo and most
 * ONVIF cameras send.
 */
class RtspAudio(private val url: String, private val user: String, private val pass: String) {
    class NoSound(message: String) : IOException(message)
    class LoginRefused : IOException("login refused")
    class Busy(status: Int) : IOException("camera busy: RTSP $status")

    val socket = Socket()
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private var cseq = 0
    private var auth: Map<String, String>? = null // the camera's WWW-Authenticate, once it asked
    private var isDigest = false
    private var session = ""
    private var keepAliveMs = 25_000L
    private var isALaw = true
    private var channel = 0

    /** Connects; the socket is there before this, so another thread can close it to cut a slow connect short. */
    fun connect() {
        val hostPort = url.removePrefix("rtsp://").substringBefore('/')
        val port = hostPort.substringAfter(':', "554").toIntOrNull() ?: 554
        socket.connect(InetSocketAddress(hostPort.substringBefore(':'), port), 10_000)
        socket.soTimeout = 15_000 // sound arrives all the time: 15 s of nothing is a dead stream
        input = BufferedInputStream(socket.getInputStream())
        output = socket.getOutputStream()
    }

    /** Sets the stream up, then hands each packet's sound to onSound until it returns false. */
    fun play(onSound: (ShortArray, Int) -> Boolean) {
        val described = request("DESCRIBE", url, "Accept: application/sdp\r\n")
        val sessionUrl = described.headers["content-base"] ?: url // where PLAY and keep-alives go, as given
        val base = if (sessionUrl.endsWith("/")) sessionUrl else "$sessionUrl/" // what relative track controls join
        val track = findAudioTrack(described.body) ?: throw NoSound("This camera sends no sound. Turn on its microphone.")
        isALaw = when (track.encoding) {
            "PCMA" -> true
            "PCMU" -> false
            else -> throw NoSound("This camera's sound is ${track.encoding}, which Peekwell can't listen to")
        }
        val trackUrl = joinControl(base, track.control)
        val setup = request("SETUP", trackUrl, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n")
        val sessionHeader = setup.headers["session"] ?: throw IOException("no session")
        session = sessionHeader.substringBefore(';').trim()
        Regex("timeout=(\\d+)").find(sessionHeader)?.let { keepAliveMs = (it.groupValues[1].toLong() * 1000 / 2).coerceIn(5_000, 30_000) }
        Regex("interleaved=(\\d+)").find(setup.headers["transport"] ?: "")?.let { channel = it.groupValues[1].toInt() }
        request("PLAY", sessionUrl, "Range: npt=0.000-\r\n")

        var nextKeepAlive = System.currentTimeMillis() + keepAliveMs
        var pcm = ShortArray(2048)
        while (true) {
            if (System.currentTimeMillis() >= nextKeepAlive) {
                send("GET_PARAMETER", sessionUrl, "")
                nextKeepAlive = System.currentTimeMillis() + keepAliveMs
            }
            val first = input.read()
            if (first < 0) throw EOFException("stream ended")
            if (first != '$'.code) { // an answer to a keep-alive: read past it
                readResponse(first)
                continue
            }
            val ch = readByte()
            val length = (readByte() shl 8) or readByte()
            val packet = readFully(length)
            if (ch != channel) continue // RTCP
            val payload = rtpPayloadStart(packet) ?: continue
            val count = rtpPayloadEnd(packet) - payload
            if (pcm.size < count) pcm = ShortArray(count)
            for (i in 0 until count) {
                val b = packet[payload + i].toInt() and 0xFF
                pcm[i] = if (isALaw) ChimeDetector.decodeALaw(b) else ChimeDetector.decodeULaw(b)
            }
            if (!onSound(pcm, count)) break
        }
        runCatching { send("TEARDOWN", sessionUrl, "") }
    }

    class Response(val status: Int, val headers: Map<String, String>, val body: String)

    private fun request(method: String, uri: String, extra: String): Response {
        send(method, uri, extra)
        var response = readResponse(input.read())
        if (response.status == 401 && auth == null) {
            val challenge = response.headers["www-authenticate"] ?: throw LoginRefused()
            isDigest = challenge.startsWith("Digest", ignoreCase = true)
            auth = parseChallenge(challenge)
            send(method, uri, extra)
            response = readResponse(input.read())
        }
        if (response.status == 401) throw LoginRefused()
        if (response.status == 453 || response.status == 503) throw Busy(response.status)
        if (response.status != 200) throw IOException("$method: RTSP ${response.status}")
        return response
    }

    private fun send(method: String, uri: String, extra: String) {
        val sb = StringBuilder("$method $uri RTSP/1.0\r\nCSeq: ${++cseq}\r\nUser-Agent: Peekwell\r\n")
        auth?.let { sb.append("Authorization: ").append(buildAuthorization(method, uri, it)).append("\r\n") }
        if (session.isNotEmpty()) sb.append("Session: ").append(session).append("\r\n")
        sb.append(extra).append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun buildAuthorization(method: String, uri: String, challenge: Map<String, String>): String {
        if (!isDigest) {
            return "Basic " + java.util.Base64.getEncoder().encodeToString("$user:$pass".toByteArray())
        }
        return buildDigest(user, pass, method, uri, challenge, cseq)
    }

    private fun readResponse(firstByte: Int): Response {
        if (firstByte < 0) throw EOFException("connection closed")
        val statusLine = (firstByte.toChar() + readLine())
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("odd answer: $statusLine")
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (length > 0) String(readFully(length), Charsets.UTF_8) else ""
        return Response(status, headers, body)
    }

    private fun readLine(): String {
        val sb = StringBuilder()
        while (true) {
            val c = readByte()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) throw IOException("line too long")
        }
        return sb.toString()
    }

    private fun readByte(): Int = input.read().also { if (it < 0) throw EOFException("connection closed") }

    private fun readFully(n: Int): ByteArray {
        val bytes = ByteArray(n)
        var read = 0
        while (read < n) {
            val got = input.read(bytes, read, n - read)
            if (got < 0) throw EOFException("connection closed")
            read += got
        }
        return bytes
    }

    class AudioTrack(val encoding: String, val control: String)

    companion object {
        /** The SDP's first audio track: its encoding ("PCMA", "PCMU", "MPEG4-GENERIC", ...) and control address. */
        @JvmStatic
        fun findAudioTrack(sdp: String): AudioTrack? {
            var inAudio = false
            var isFound = false
            var payloadType = ""
            var encoding = ""
            var control = ""
            for (raw in sdp.lines()) {
                val line = raw.trim()
                if (line.startsWith("m=")) {
                    if (inAudio) break
                    inAudio = line.startsWith("m=audio")
                    if (inAudio) isFound = true
                    if (inAudio) payloadType = line.split(' ').getOrNull(3) ?: ""
                    continue
                }
                if (!inAudio) continue
                if (line.startsWith("a=rtpmap:$payloadType ")) encoding = line.substringAfter(' ').substringBefore('/').uppercase(Locale.ROOT)
                if (line.startsWith("a=control:")) control = line.removePrefix("a=control:")
            }
            if (!isFound) return null
            if (encoding.isEmpty()) encoding = when (payloadType) { "0" -> "PCMU"; "8" -> "PCMA"; else -> "type $payloadType" }
            return AudioTrack(encoding, control)
        }

        /** The track's address: control as given when absolute, else under the stream's base. */
        @JvmStatic
        fun joinControl(base: String, control: String): String = when {
            control.isEmpty() || control == "*" -> base.removeSuffix("/")
            control.startsWith("rtsp://", ignoreCase = true) -> control
            else -> base + control.removePrefix("/")
        }

        /** Where the sound starts in an RTP packet, past its header, CSRCs and any extension; null when malformed. */
        @JvmStatic
        fun rtpPayloadStart(packet: ByteArray): Int? {
            if (packet.size < 12 || (packet[0].toInt() and 0xC0) != 0x80) return null
            var start = 12 + 4 * (packet[0].toInt() and 0x0F)
            if (packet[0].toInt() and 0x10 != 0) {
                if (packet.size < start + 4) return null
                start += 4 + 4 * (((packet[start + 2].toInt() and 0xFF) shl 8) or (packet[start + 3].toInt() and 0xFF))
            }
            return if (start <= rtpPayloadEnd(packet)) start else null
        }

        /** Where the sound ends in an RTP packet: before any padding. */
        @JvmStatic
        fun rtpPayloadEnd(packet: ByteArray): Int =
            if (packet.isNotEmpty() && packet[0].toInt() and 0x20 != 0) packet.size - (packet.last().toInt() and 0xFF) else packet.size

        /** realm, nonce, qop... from a WWW-Authenticate header. */
        @JvmStatic
        fun parseChallenge(header: String): Map<String, String> =
            Regex("""(\w+)=(?:"([^"]*)"|([^,\s]*))""").findAll(header.substringAfter(' '))
                .associate { it.groupValues[1].lowercase(Locale.ROOT) to it.groupValues[2].ifEmpty { it.groupValues[3] } }

        /** A Digest Authorization header (RFC 2617, MD5), with qop=auth when the camera offers it. */
        @JvmStatic
        fun buildDigest(user: String, pass: String, method: String, uri: String, challenge: Map<String, String>, nc: Int): String {
            val realm = challenge["realm"] ?: ""
            val nonce = challenge["nonce"] ?: ""
            val ha1 = md5("$user:$realm:$pass")
            val ha2 = md5("$method:$uri")
            val qop = challenge["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
            val sb = StringBuilder("Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\"")
            if (qop != null) {
                val count = "%08x".format(nc)
                val cnonce = md5(nonce + nc).take(16)
                sb.append(", qop=auth, nc=$count, cnonce=\"$cnonce\", response=\"${md5("$ha1:$nonce:$count:$cnonce:auth:$ha2")}\"")
            } else {
                sb.append(", response=\"${md5("$ha1:$nonce:$ha2")}\"")
            }
            challenge["opaque"]?.let { sb.append(", opaque=\"$it\"") }
            challenge["algorithm"]?.let { sb.append(", algorithm=$it") } // a token, unquoted (RFC 2617)
            return sb.toString()
        }

        private fun md5(s: String): String =
            MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
