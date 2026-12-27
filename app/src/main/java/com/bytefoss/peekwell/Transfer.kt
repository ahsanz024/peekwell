package com.bytefoss.peekwell

import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Send setup / Get setup (see SetupTransfer): the device with the cameras sends them, logins and settings too, to one
 * that waits for them on the same Wi-Fi. Opened from Settings, and from the welcome screen of a device with none.
 */
class TransferActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val isSending = intent.getStringExtra(MODE) == SEND
        setContent {
            CamTheme {
                Column(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)
                        .pageInsets().verticalScroll(rememberScrollState()).pageMargins(horizontal = 96.dp, vertical = 40.dp),
                ) {
                    if (isSending) SendSetup() else GetSetup { startActivity(Intent(this@TransferActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)); finish() }
                }
            }
        }
    }

    companion object {
        const val MODE = "mode"
        const val SEND = "send"
        const val GET = "get"
    }
}

/** A device waiting for a setup, as found on the network. */
class FoundDevice(val name: String, val host: InetAddress, val port: Int)

/** The network side: a device that waits says so over DNS-SD (Bonjour), under its name; a sender looks for them. */
object SetupNetwork {
    private const val SERVICE_TYPE = "_peekwell-setup._tcp"
    private const val TAG = "peekwell"

    /**
     * This device's name as it's announced and shown: its settings' name ("Abu's Room TV"), or its model, made plain
     * (see plainName).
     */
    fun deviceName(ctx: Context): String =
        plainName(Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME).orEmpty(), Build.MODEL)

    /**
     * Letters, digits, spaces and hyphens only, at most 40 of them: Android 14's network discovery never announces a
     * name with an apostrophe in it ("Abu's Room TV" stayed unseen, "Abus Room TV" showed at once), so the other device
     * found nothing. Other punctuation and non-English letters are left out for the same reason. The model when
     * nothing is left, and "Peekwell" when not even that.
     */
    @JvmStatic
    fun plainName(name: String, model: String): String {
        fun plain(text: String) = text.replace(Regex("[^A-Za-z0-9 -]"), "").replace(Regex(" +"), " ").trim().take(40).trim()
        return plain(name).ifEmpty { plain(model) }.ifEmpty { "Peekwell" }
    }

    /** Says on the network that [name] waits for a setup on [port], until stopped. */
    class Advertiser(ctx: Context, private val name: String, private val port: Int, private val onFailed: () -> Unit) {
        private val nsd = ctx.getSystemService(NsdManager::class.java)
        private val main = Handler(Looper.getMainLooper())
        private var listener: NsdManager.RegistrationListener? = null

        fun start() {
            val info = NsdServiceInfo().apply { serviceName = name; serviceType = SERVICE_TYPE; port = this@Advertiser.port }
            listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) { Log.d(TAG, "waiting for a setup as ${info.serviceName}") }
                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                    Log.w(TAG, "couldn't announce: $code")
                    listener = null
                    main.post(onFailed)
                }
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            }.also { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, it) }
        }

        fun stop() {
            listener?.let { runCatching { nsd.unregisterService(it) } }
            listener = null
        }
    }

    /** Finds the devices waiting for a setup, telling [onChange] on the main thread each time the list changes. */
    class Finder(ctx: Context, private val onChange: (List<FoundDevice>) -> Unit, private val onFailed: () -> Unit) {
        private val nsd = ctx.getSystemService(NsdManager::class.java)
        private val main = Handler(Looper.getMainLooper())
        private val found = LinkedHashMap<String, FoundDevice>()
        // NsdManager resolves one service at a time: the rest wait their turn
        private val toResolve = ArrayDeque<NsdServiceInfo>()
        private var isResolving = false
        private var isStopped = false
        private val discovery = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = main.post { toResolve += info; resolveNext() }.let {}
            override fun onServiceLost(info: NsdServiceInfo) = main.post {
                if (found.remove(info.serviceName) != null) onChange(found.values.toList())
            }.let {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                Log.w(TAG, "couldn't look for devices: $code")
                main.post(onFailed)
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }

        /** Starts looking; again after it failed. */
        fun start() {
            isStopped = false
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        }

        fun stop() {
            isStopped = true
            runCatching { nsd.stopServiceDiscovery(discovery) }
        }

        @Suppress("DEPRECATION") // its replacement is Android 14 and later only
        private fun resolveNext() {
            if (isResolving || isStopped) return
            val next = toResolve.removeFirstOrNull() ?: return
            isResolving = true
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) = main.post {
                    isResolving = false
                    val host = info.host
                    if (!isStopped && host != null) {
                        found[info.serviceName] = FoundDevice(info.serviceName, host, info.port)
                        onChange(found.values.toList())
                    }
                    resolveNext()
                }.let {}

                override fun onResolveFailed(info: NsdServiceInfo, code: Int) = main.post {
                    isResolving = false
                    Log.w(TAG, "couldn't reach ${info.serviceName}: $code")
                    resolveNext()
                }.let {}
            })
        }
    }
}

/** How long either side waits for the other: for a person to compare codes and press OK. */
private const val WAIT_MS = 180_000

private sealed interface GetState {
    data class Waiting(val problem: String? = null, val canRetry: Boolean = false) : GetState
    data class Comparing(val code: String, val fromName: String) : GetState
    class Ready(val setup: SetupTransfer.Setup, val code: String) : GetState
    data class Done(val cameras: Int) : GetState
}

/** The device getting a setup: waits on the network, shows the code, then asks how to use what came. */
@Composable
private fun GetSetup(onFinished: () -> Unit) {
    val ctx = LocalContext.current
    val name = remember { SetupNetwork.deviceName(ctx) }
    var state by remember { mutableStateOf<GetState>(GetState.Waiting()) }
    val server = remember { ServerSocket() }
    val advertiser = remember { mutableStateOf<SetupNetwork.Advertiser?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { server.close() }
            advertiser.value?.stop()
        }
    }
    LaunchedEffect(Unit) {
        try {
            withContext(Dispatchers.IO) { server.bind(InetSocketAddress(0)) }
        } catch (e: IOException) {
            state = GetState.Waiting("Can't wait for a setup on this network: ${e.message}")
            return@LaunchedEffect
        }
        advertiser.value = SetupNetwork.Advertiser(ctx, name, server.localPort) {
            if (state is GetState.Waiting) state = GetState.Waiting("This device can't be found on this network. Check it's on the same Wi-Fi as the other one, then try again.", canRetry = true)
        }.also { it.start() }
        // one sender at a time; one that fails or is cancelled leaves this waiting for the next
        while (isActive) {
            val socket = try {
                withContext(Dispatchers.IO) { server.accept() }
            } catch (e: IOException) {
                break // closed: the screen is gone
            }
            try {
                socket.soTimeout = WAIT_MS
                val (session, fromName) = withContext(Dispatchers.IO) { SetupTransfer.startReceiving(socket, name) }
                state = GetState.Comparing(session.code, fromName)
                val setup = withContext(Dispatchers.IO) { SetupTransfer.receiveSetup(socket, session) }
                state = GetState.Ready(setup, session.code)
                break
            } catch (e: IOException) {
                Log.w("peekwell", "setup not received", e)
                state = GetState.Waiting("Nothing was received: ${e.message ?: "the other device stopped"}. Try again from it.")
            } finally {
                withContext(Dispatchers.IO) { runCatching { socket.close() } }
            }
        }
        advertiser.value?.stop()
        advertiser.value = null
    }
    Title("Get setup from another device")
    val focus = remember { FocusRequester() }
    when (val shown = state) {
        is GetState.Waiting -> {
            Body("On the device that has your cameras, open Peekwell's Settings, choose Send setup to another device, then choose this one:")
            Highlight(name)
            Body("Both devices need to be on the same Wi-Fi. This screen waits until the setup arrives.")
            shown.problem?.let { Problem(it) }
            if (shown.canRetry) {
                FilledTonalButton(
                    { state = GetState.Waiting(); advertiser.value?.start() },
                    modifier = Modifier.padding(top = 16.dp).focusRequester(focus).focusIndicator(CircleShape), shapes = ButtonDefaults.shapes(),
                ) { Text("Try again") }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
            } else {
                Waiting()
            }
        }
        is GetState.Comparing -> {
            Body("${shown.fromName} wants to send its setup. Check that it shows this code:")
            Highlight(SetupTransfer.formatCode(shown.code))
            Body("If it does, choose Yes, send on ${shown.fromName}. If it doesn't, choose No there.")
            Waiting()
        }
        is GetState.Ready -> {
            val setup = shown.setup
            val current = remember { Cam.loadCameras(ctx) }
            val names = setup.cameraNames
            Body("${setup.fromName.ifEmpty { "The other device" }} sent " +
                (if (names.isEmpty()) "its settings" else "${names.size} camera${if (names.size == 1) "" else "s"} (${names.joinToString(", ")}), their logins and its settings") + ".")
            // the codes compared here too: a setup is used only from the device whose code matched
            var isCodeConfirmed by remember { mutableStateOf(false) }
            fun use(replace: Boolean) {
                val prefs = Cam.getSettings(ctx)
                SetupTransfer.writeSettings(prefs, SetupTransfer.mergeSettings(prefs.all, setup, replace))
                MotionService.syncService(ctx, true)
                CameraWidget.update(ctx)
                state = GetState.Done(Cam.loadCameras(ctx).size)
            }
            if (!isCodeConfirmed) {
                Body("Did ${setup.fromName.ifEmpty { "the other device" }} show this code?")
                Highlight(SetupTransfer.formatCode(shown.code))
                Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Button({ isCodeConfirmed = true }, modifier = Modifier.focusRequester(focus).focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                        Text("Yes, it matches")
                    }
                    FilledTonalButton(onFinished, modifier = Modifier.focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                        Text("No, don't use it")
                    }
                }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
            } else {
                Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (current.isEmpty()) {
                        Button({ use(replace = true) }, modifier = Modifier.focusRequester(focus).focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                            Text("Use this setup")
                        }
                    } else {
                        Button({ use(replace = true) }, modifier = Modifier.focusRequester(focus).focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                            Text("Replace everything here")
                        }
                        FilledTonalButton({ use(replace = false) }, modifier = Modifier.focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                            Text("Add new cameras only")
                        }
                    }
                    FilledTonalButton(onFinished, modifier = Modifier.focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) { Text("Cancel") }
                }
                if (current.isNotEmpty()) {
                    Body("This device has ${current.size} camera${if (current.size == 1) "" else "s"}. Replace makes it a copy of " +
                        "the other device. Add keeps them and this device's settings, and adds the cameras it doesn't have.")
                }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
            }
        }
        is GetState.Done -> {
            // read again on coming back from Android's setting, where Allow pop-ups goes
            var canPopUp by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
            LifecycleResumeEffect(Unit) {
                canPopUp = Settings.canDrawOverlays(ctx)
                onPauseOrDispose {}
            }
            Body("Peekwell is set up here with ${shown.cameras} camera${if (shown.cameras == 1) "" else "s"}.")
            if (Cam.isAlertsOn(ctx) && !canPopUp) {
                Body("Motion alerts are on: allow Peekwell to show its pop-ups over other apps, or they won't appear.")
            }
            Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onFinished, modifier = Modifier.focusRequester(focus).focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                    Text("See the cameras")
                }
                if (Cam.isAlertsOn(ctx) && !canPopUp) {
                    FilledTonalButton({ askOverlayPermission(ctx) }, modifier = Modifier.focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                        Text("Allow pop-ups")
                    }
                }
            }
            LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        }
    }
}

private sealed interface SendState {
    data class Choosing(val problem: String? = null) : SendState
    data class Connecting(val toName: String) : SendState
    class Comparing(val socket: Socket, val session: SetupTransfer.Session, val toName: String) : SendState {
        var isHandedOff = false // to send(), which closes it when done
    }
    data class Sending(val toName: String) : SendState
    data class Sent(val toName: String, val code: String) : SendState
}

/** The device with the cameras: lists the devices waiting, and sends once the codes match. */
@Composable
private fun SendSetup() {
    val ctx = LocalContext.current
    val activity = ctx as? ComponentActivity
    val name = remember { SetupNetwork.deviceName(ctx) }
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf(emptyList<FoundDevice>()) }
    var state by remember { mutableStateOf<SendState>(SendState.Choosing()) }
    var isSearchFailed by remember { mutableStateOf(false) }
    val finder = remember { SetupNetwork.Finder(ctx, { devices = it }, { isSearchFailed = true }) }
    DisposableEffect(Unit) {
        finder.start()
        onDispose { finder.stop() }
    }
    // a connection waiting for the codes to be compared ends with the screen
    val comparing = state as? SendState.Comparing
    DisposableEffect(comparing) {
        onDispose { comparing?.takeIf { !it.isHandedOff }?.let { c -> scope.launch(Dispatchers.IO) { runCatching { c.socket.close() } } } }
    }
    fun connect(device: FoundDevice) {
        state = SendState.Connecting(device.name)
        val socket = Socket()
        scope.launch {
            try {
                val (session, toName) = withContext(Dispatchers.IO) {
                    socket.connect(InetSocketAddress(device.host, device.port), 10_000)
                    socket.soTimeout = WAIT_MS
                    SetupTransfer.startSending(socket, name)
                }
                state = SendState.Comparing(socket, session, toName)
            } catch (e: IOException) {
                withContext(Dispatchers.IO) { runCatching { socket.close() } }
                state = SendState.Choosing("Couldn't reach ${device.name}: ${e.message ?: "no answer"}")
            }
        }.invokeOnCompletion { cause ->
            // the screen went while connecting: stop trying now rather than at the timeout
            if (cause != null) Thread { runCatching { socket.close() } }.start()
        }
    }
    fun send(shown: SendState.Comparing) {
        shown.isHandedOff = true
        state = SendState.Sending(shown.toName)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val setup = SetupTransfer.exportSetup(Cam.getSettings(ctx).all, name)
                    SetupTransfer.sendSetup(shown.socket, shown.session, setup)
                }
                state = SendState.Sent(shown.toName, shown.session.code)
            } catch (e: IOException) {
                state = SendState.Choosing("Not sent to ${shown.toName}: ${e.message ?: "it stopped answering"}")
            } finally {
                withContext(Dispatchers.IO) { runCatching { shown.socket.close() } }
            }
        }
    }
    Title("Send setup to another device")
    val focus = remember { FocusRequester() }
    when (val shown = state) {
        is SendState.Choosing -> {
            Body("Sends your cameras, their logins and your settings to another device on this Wi-Fi. On it, open Peekwell's " +
                "Settings and choose Get setup from another device (or Copy from another device on its welcome screen).")
            shown.problem?.let { Problem(it) }
            if (isSearchFailed) {
                Problem("Can't look for devices on this network. Check this device is on the Wi-Fi, then try again.")
                FilledTonalButton(
                    { isSearchFailed = false; finder.start() },
                    modifier = Modifier.padding(top = 16.dp).focusRequester(focus).focusIndicator(CircleShape), shapes = ButtonDefaults.shapes(),
                ) { Text("Try again") }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
            } else if (devices.isEmpty()) {
                Body("Looking for devices waiting for a setup…")
                Waiting()
            } else {
                Body("Choose the device to send to:")
                Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    devices.forEachIndexed { i, device ->
                        FilledTonalButton(
                            { connect(device) },
                            modifier = (if (i == 0) Modifier.focusRequester(focus) else Modifier).focusIndicator(CircleShape),
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(device.name) }
                    }
                }
                LaunchedEffect(devices.isNotEmpty()) { runCatching { focus.requestFocus() } }
            }
        }
        is SendState.Connecting -> {
            Body("Connecting to ${shown.toName}…")
            Waiting()
        }
        is SendState.Comparing -> {
            Body("Does ${shown.toName} show this code?")
            Highlight(SetupTransfer.formatCode(shown.session.code))
            Body("Send only if it's the same: then your camera logins go to that device and no other.")
            Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button({ send(shown) }, modifier = Modifier.focusRequester(focus).focusIndicator(CircleShape), shapes = ButtonDefaults.shapes()) {
                    Text("Yes, send")
                }
                FilledTonalButton(
                    { state = SendState.Choosing("Not sent: the codes didn't match") },
                    modifier = Modifier.focusIndicator(CircleShape), shapes = ButtonDefaults.shapes(),
                ) { Text("No") }
            }
            LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        }
        is SendState.Sending -> {
            Body("Sending to ${shown.toName}…")
            Waiting()
        }
        is SendState.Sent -> {
            Body("Sent to ${shown.toName}. Finish on that device: it asks whether it shows this code too, then how to use the setup.")
            Highlight(SetupTransfer.formatCode(shown.code))
            Button({ activity?.finish() }, modifier = Modifier.padding(top = 24.dp).focusRequester(focus).focusIndicator(CircleShape),
                shapes = ButtonDefaults.shapes()) { Text("Done") }
            LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        }
    }
}

@Composable
private fun Title(text: String) = Text(text, style = MaterialTheme.typography.headlineLargeEmphasized, color = MaterialTheme.colorScheme.onSurface)

@Composable
private fun Body(text: String) = Text(text, Modifier.padding(top = 16.dp).widthIn(max = 640.dp),
    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Highlight(text: String) = Text(text, Modifier.padding(top = 16.dp),
    style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Problem(text: String) = Text(text, Modifier.padding(top = 16.dp).widthIn(max = 640.dp),
    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Waiting() = ContainedLoadingIndicator(Modifier.padding(top = 24.dp))
