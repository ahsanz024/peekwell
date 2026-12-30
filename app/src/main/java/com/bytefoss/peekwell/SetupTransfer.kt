package com.bytefoss.peekwell

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Moves a Peekwell setup (cameras, their logins, and the settings) from one device to another over the local network.
 *
 * The device getting the setup waits, found on the network by its name (see SetupNetwork). The one sending connects,
 * and the two agree a key (ECDH, P-256) that nobody listening can work out. Each shows a 6-digit code made from
 * that key: the same on both screens only when they're talking to each other directly. The setup, logins included,
 * goes only once the sender's user has seen the codes match, sealed with that key (AES-GCM), and is used only once
 * the receiver's user chooses to.
 */
object SetupTransfer {
    /** Format of what's sent; a device refuses one newer than it knows. */
    private const val VERSION = 1
    private const val HELLO = "peekwell-setup-1"
    private const val MAX_FRAME = 1 shl 20 // a setup is a few KB: anything near this is not one
    private val AAD = HELLO.toByteArray()

    /**
     * Settings that stay with a device: whether it alerts at all (a phone may stay quiet while the TV alerts), how its
     * own TV crops the picture, a pause for a while, bookkeeping.
     */
    private val KEPT_HERE = setOf("alerts", "screen_inset", "paused_until", "pause_minutes", "streams_checked", "doorbell")
    private const val CAMS = "cams"

    // ---- what's sent ----------------------------------------------------------------------------------------------

    /** The setup to send: every saved setting with its type, but those that belong to this device. */
    @JvmStatic
    fun exportSetup(prefs: Map<String, *>, fromName: String): String {
        val settings = JSONObject()
        for ((key, value) in prefs.toSortedMap()) {
            if (key in KEPT_HERE) continue
            val typed = when (value) {
                is Boolean -> JSONObject().put("b", value)
                is Int -> JSONObject().put("i", value)
                is Long -> JSONObject().put("l", value)
                is Float -> JSONObject().put("f", value.toDouble())
                is String -> JSONObject().put("s", value)
                is Set<*> -> JSONObject().put("ss", JSONArray(value.filterIsInstance<String>().sorted()))
                else -> continue
            }
            settings.put(key, typed)
        }
        return JSONObject().put("version", VERSION).put("from", fromName).put("settings", settings).toString()
    }

    /** A setup received, read: where it's from, its settings, and its cameras' names. */
    class Setup(val fromName: String, val settings: Map<String, Any>) {
        val cameraNames: List<String> = (settings[CAMS] as? String)?.let(::readCameraNames).orEmpty()
    }

    /** Reads what exportSetup wrote; throws IOException when it isn't a setup this version can use. */
    @JvmStatic
    @Throws(IOException::class)
    fun readSetup(json: String): Setup {
        try {
            val root = JSONObject(json)
            if (root.getInt("version") > VERSION) throw IOException("the other device has a newer Peekwell: update this one first")
            val settings = root.getJSONObject("settings")
            val values = LinkedHashMap<String, Any>()
            for (key in settings.keys()) {
                if (key in KEPT_HERE) continue
                val typed = settings.getJSONObject(key)
                values[key] = when {
                    typed.has("b") -> typed.getBoolean("b")
                    typed.has("i") -> typed.getInt("i")
                    typed.has("l") -> typed.getLong("l")
                    typed.has("f") -> typed.getDouble("f").toFloat()
                    typed.has("s") -> typed.getString("s")
                    typed.has("ss") -> typed.getJSONArray("ss").let { a -> (0 until a.length()).map(a::getString).toSet() }
                    else -> continue
                }
            }
            return Setup(root.optString("from"), values)
        } catch (e: org.json.JSONException) {
            throw IOException("what the other device sent isn't a Peekwell setup", e)
        }
    }

    /**
     * The settings after using a setup: all of it, in place of what's here (replace), or only the cameras this device
     * doesn't have, added after its own, with its own settings kept.
     */
    @JvmStatic
    fun mergeSettings(current: Map<String, *>, incoming: Setup, replace: Boolean): Map<String, Any?> {
        if (replace) return current.filterKeys { it in KEPT_HERE } + incoming.settings
        val incomingCams = incoming.settings[CAMS] as? String ?: return current
        return current + (CAMS to addCameras(current[CAMS] as? String ?: "[]", incomingCams))
    }

    /** The cameras in [current], then those in [incoming] it doesn't have: the same IP, or the same device ID. */
    @JvmStatic
    fun addCameras(current: String, incoming: String): String {
        val result = JSONArray(current)
        val hosts = HashSet<String>()
        val ids = HashSet<String>()
        fun note(camera: JSONObject) {
            hosts += camera.optString("host").substringBefore(':')
            camera.optString("device_id").takeIf { it.isNotEmpty() }?.let { ids += it }
        }
        for (i in 0 until result.length()) note(result.getJSONObject(i))
        val added = JSONArray(incoming)
        for (i in 0 until added.length()) {
            val camera = added.getJSONObject(i)
            val id = camera.optString("device_id")
            if (camera.optString("host").substringBefore(':') in hosts || (id.isNotEmpty() && id in ids)) continue
            result.put(camera)
            note(camera)
        }
        return result.toString()
    }

    /** Writes merged settings (from mergeSettings) in place of all that's saved. */
    @JvmStatic
    fun writeSettings(prefs: SharedPreferences, settings: Map<String, Any?>) {
        val editor = prefs.edit().clear()
        for ((key, value) in settings) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        editor.commit() // before the cameras are reloaded and alerts restarted
    }

    private fun readCameraNames(cams: String): List<String> = try {
        val array = JSONArray(cams)
        (0 until array.length()).map { array.getJSONObject(it).optString("name") }
    } catch (e: org.json.JSONException) {
        emptyList()
    }

    // ---- the key and the code -------------------------------------------------------------------------------------

    /** This side's half of the key agreement: a fresh key pair for every transfer, never stored. */
    class Handshake {
        private val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        val publicKey: ByteArray get() = pair.public.encoded

        /** The session with the device whose public key is [theirs]; isSender says which side this is. */
        @Throws(GeneralSecurityException::class)
        fun agree(theirs: ByteArray, isSender: Boolean): Session {
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(pair.private)
            agreement.doPhase(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(theirs)), true)
            val secret = agreement.generateSecret()
            return if (isSender) deriveSession(secret, publicKey, theirs) else deriveSession(secret, theirs, publicKey)
        }
    }

    /** The key both sides seal the setup with, and the code both screens show. */
    class Session(private val key: ByteArray, val code: String) {
        fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(AAD)
            return iv + cipher.doFinal(plain)
        }

        /** Throws when it wasn't sealed with this session's key, or was changed on the way. */
        @Throws(GeneralSecurityException::class)
        fun open(sealed: ByteArray): ByteArray {
            if (sealed.size < 12 + 16) throw GeneralSecurityException("too short")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, 12))
            cipher.updateAAD(AAD)
            return cipher.doFinal(sealed, 12, sealed.size - 12)
        }
    }

    /**
     * The session from the shared secret (HKDF-SHA256, salted with both public keys, the sender's first). Someone
     * relaying between the two would hold a different secret with each, so the two screens would show different
     * codes: a match by chance is one in a million.
     */
    @JvmStatic
    fun deriveSession(secret: ByteArray, senderKey: ByteArray, receiverKey: ByteArray): Session {
        val salt = MessageDigest.getInstance("SHA-256").digest(senderKey + receiverKey)
        val prk = hmac(salt, secret)
        val key = hmac(prk, "key".toByteArray() + 1.toByte())
        val codeBytes = hmac(prk, "code".toByteArray() + 1.toByte())
        val code = (ByteBuffer.wrap(codeBytes).int and 0x7fffffff) % 1_000_000
        return Session(key, "%06d".format(code))
    }

    /** The code as shown, in two halves: "123 456". */
    @JvmStatic
    fun formatCode(code: String): String = code.substring(0, 3) + " " + code.substring(3)

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    // ---- the conversation -----------------------------------------------------------------------------------------

    /** The sender's side, up to the code: says hello and its key, and learns the receiver's name and session. */
    @JvmStatic
    @Throws(IOException::class)
    fun startSending(socket: Socket, myName: String): Pair<Session, String> {
        val handshake = Handshake()
        val out = DataOutputStream(socket.getOutputStream())
        val input = DataInputStream(socket.getInputStream())
        writeFrame(out, HELLO.toByteArray())
        writeFrame(out, handshake.publicKey)
        writeFrame(out, myName.toByteArray())
        val theirKey = readFrame(input)
        val theirName = String(readFrame(input))
        return agreeOrFail(handshake, theirKey, isSender = true) to theirName
    }

    /** The receiver's side, up to the code: checks the hello, answers with its own key and name. */
    @JvmStatic
    @Throws(IOException::class)
    fun startReceiving(socket: Socket, myName: String): Pair<Session, String> {
        val out = DataOutputStream(socket.getOutputStream())
        val input = DataInputStream(socket.getInputStream())
        if (String(readFrame(input)) != HELLO) throw IOException("not a Peekwell setup")
        val theirKey = readFrame(input)
        val theirName = String(readFrame(input))
        val handshake = Handshake()
        writeFrame(out, handshake.publicKey)
        writeFrame(out, myName.toByteArray())
        return agreeOrFail(handshake, theirKey, isSender = false) to theirName
    }

    /** Sends the setup, sealed, once the codes matched; returns when the receiver has it. */
    @JvmStatic
    @Throws(IOException::class)
    fun sendSetup(socket: Socket, session: Session, setupJson: String) {
        writeFrame(DataOutputStream(socket.getOutputStream()), session.seal(setupJson.toByteArray()))
        val ack = readFrame(DataInputStream(socket.getInputStream()))
        try {
            if (String(session.open(ack)) != "received") throw IOException("the other device didn't get it")
        } catch (e: GeneralSecurityException) {
            throw IOException("the other device didn't get it", e)
        }
    }

    /** Waits for the sealed setup, opens it, and says so; throws when it wasn't sealed with this session's key. */
    @JvmStatic
    @Throws(IOException::class)
    fun receiveSetup(socket: Socket, session: Session): Setup {
        val sealed = readFrame(DataInputStream(socket.getInputStream()))
        val json = try {
            String(session.open(sealed))
        } catch (e: GeneralSecurityException) {
            throw IOException("the codes didn't match", e)
        }
        val setup = readSetup(json)
        writeFrame(DataOutputStream(socket.getOutputStream()), session.seal("received".toByteArray()))
        return setup
    }

    private fun agreeOrFail(handshake: Handshake, theirKey: ByteArray, isSender: Boolean): Session = try {
        handshake.agree(theirKey, isSender)
    } catch (e: GeneralSecurityException) {
        throw IOException("the other device's key isn't valid", e)
    }

    @JvmStatic
    @Throws(IOException::class)
    fun writeFrame(out: DataOutputStream, bytes: ByteArray) {
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    @JvmStatic
    @Throws(IOException::class)
    fun readFrame(input: DataInputStream): ByteArray {
        val size = input.readInt()
        if (size !in 0..MAX_FRAME) throw IOException("not a Peekwell setup")
        return ByteArray(size).also(input::readFully)
    }
}
