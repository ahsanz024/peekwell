@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.bytefoss.peekwell

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.os.SystemClock

/** How several 16:9 pictures share a screen: as many columns as make each picture largest. */
object MultiLayout {
    /**
     * The columns for [count] pictures on a [width] by [height] screen, [gap] apart: two side by side on a 16:9 TV,
     * one above the other on a phone held upright, two by two for three or four.
     */
    @JvmStatic
    fun columns(count: Int, width: Float, height: Float, gap: Float): Int {
        if (count <= 1) return 1
        // more columns first, so a tie goes to side by side: on a 16:9 screen two stacked are as large as two side by
        // side, but stacked would leave the sides of the screen empty and a remote's Left and Right doing nothing
        return (count downTo 1).maxBy { columns ->
            val rows = (count + columns - 1) / columns
            tileWidth(columns, rows, width, height, gap)
        }
    }

    /** The width of each picture, 16:9, with [columns] by [rows] of them fitted in. */
    @JvmStatic
    fun tileWidth(columns: Int, rows: Int, width: Float, height: Float, gap: Float): Float {
        val byWidth = (width - gap * (columns - 1)) / columns
        val byHeight = (height - gap * (rows - 1)) / rows * 16f / 9f
        return minOf(byWidth, byHeight).coerceAtLeast(0f)
    }
}

/**
 * Every camera at once, as large as the screen allows: two side by side on a 1920×1080 TV, each 960×540. One of them
 * is chosen, ringed and heard; the arrows choose another, OK opens it full screen. On a phone a tap chooses and a tap
 * on the chosen one opens it.
 */
@Composable
fun AllCameras(cams: List<Cam>, chosen: Int, onChoose: (Int) -> Unit, onOpen: (Int) -> Unit) {
    val started by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    KeepScreenOn()
    val isTv = isTv()
    // what the keys do shows for 3 seconds on opening, and again on a key; the names stay
    var hintRequest by remember { mutableIntStateOf(0) }
    val hints = rememberFading(hintRequest)
    val laidOutColumns = remember { IntArray(1) { 1 } } // as last laid out, for the arrows
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)
            .focusRequester(focus).focusable()
            .onKeyEvent { keyEvent ->
                val isDown = keyEvent.type == KeyEventType.KeyDown
                val isOk = keyEvent.key == Key.DirectionCenter || keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter
                if (isOk) {
                    if (!isDown) onOpen(chosen)
                    return@onKeyEvent true
                }
                val columns = laidOutColumns[0]
                val next = when (keyEvent.key) {
                    Key.DirectionLeft -> if (chosen % columns > 0) chosen - 1 else chosen
                    Key.DirectionRight -> if (chosen % columns < columns - 1) chosen + 1 else chosen
                    Key.DirectionUp -> chosen - columns
                    Key.DirectionDown -> chosen + columns
                    else -> return@onKeyEvent false
                }
                if (isDown) {
                    if (next in cams.indices) onChoose(next)
                    hintRequest++
                }
                true
            },
    ) {
        val density = LocalDensity.current
        val gap = 6.dp
        val (width, height, gapPx) = with(density) { Triple(maxWidth.toPx(), maxHeight.toPx(), gap.toPx()) }
        val columns = MultiLayout.columns(cams.size, width, height, gapPx)
        laidOutColumns[0] = columns
        val rows = (cams.size + columns - 1) / columns
        val tileWidthPx = MultiLayout.tileWidth(columns, rows, width, height, gapPx)
        val tileWidth = with(density) { tileWidthPx.toDp() }
        val tileHeight = tileWidth * 9f / 16f
        // the main stream while there are at most two and each is shown large: the sub stream would look soft at
        // 960×540. More at once get the sub stream, so the TV isn't decoding several HD streams together
        val hd = cams.size <= 2 && tileWidthPx >= 800f
        Column(
            Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(gap, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            for (row in 0 until rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (i in row * columns until minOf(cams.size, (row + 1) * columns)) {
                        val cam = cams[i]
                        val isChosen = i == chosen && cams.size > 1
                        var hasSound by remember(cam) { mutableStateOf(true) } // until its stream says
                        // a failed camera retries on its own every 30 s; choosing it tries at once
                        var isFailed by remember(cam) { mutableStateOf(false) }
                        var retryRequest by remember(cam) { mutableIntStateOf(0) }
                        LaunchedEffect(isChosen) { if (isChosen && isFailed) retryRequest++ }
                        Box(
                            Modifier.size(tileWidth, tileHeight)
                                .pointerInput(i, chosen) {
                                    detectTapGestures { if (i == chosen) onOpen(i) else onChoose(i) }
                                },
                        ) {
                            if (started.isAtLeast(Lifecycle.State.STARTED)) {
                                LiveVideo(
                                    cam, hd, Modifier.fillMaxSize(), muted = i != chosen || !cam.isSoundOn, isFitted = true,
                                    onHasSound = { hasSound = it }, retryRequest = retryRequest, onFailed = { isFailed = it },
                                )
                            }
                            if (isChosen) Box(Modifier.fillMaxSize().border(3.dp, MaterialTheme.colorScheme.primary))
                            StatusLabel(
                                if (!isChosen) cam.name else if (!cam.isSoundOn) "${cam.name}  ·  Muted"
                                else if (hasSound) "${cam.name}  ·  Sound" else "${cam.name}  ·  No sound",
                                if (isChosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                Modifier.align(Alignment.TopStart).padding(if (isTv) 16.dp else 8.dp),
                                isSmall = true,
                            )
                        }
                    }
                }
            }
        }
        Row(
            Modifier.align(Alignment.BottomStart).padding(start = if (isTv) 48.dp else 16.dp, bottom = if (isTv) 27.dp else 16.dp)
                .alpha(hints),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (isTv) {
                if (cams.size > 1) KeyHint(if (rows > 1) "◀ ▶ ▲ ▼" else "◀ ▶", "Choose sound, or retry a camera")
                KeyHint("OK", "Full screen")
                KeyHint("Back", "Cameras")
            } else {
                KeyHint("Tap", "Choose")
                KeyHint("Tap again", "Full screen")
            }
        }
    }
}

/**
 * One camera at a time, full screen, each for a few seconds (3 or 5, set in Settings), round and round, on the sub
 * stream. The next camera is already playing out of sight, so a switch shows it at once rather than after it connects. OK holds the
 * camera on screen and resumes; Left and Right go back or on at once.
 */
@Composable
fun CycleCameras(cams: List<Cam>) {
    val ctx = LocalContext.current
    var seconds by remember { mutableIntStateOf(Cam.getCycleSeconds(ctx)) }
    val started by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    KeepScreenOn()
    val isTv = isTv()
    var index by rememberSaveable { mutableIntStateOf(0) }
    var isHeld by rememberSaveable { mutableStateOf(false) }
    val next = (index + 1) % cams.size
    // How far through this camera's turn, 0 to 1: a thin bar along the bottom fills up to the switch. The turn is
    // timed by the clock, not an animation: with the TV's animations off an animation ends at once, and every camera
    // would flash past. The bar reads it only while drawing, so its filling redraws the bar, not the screen
    var turn by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(index, isHeld, started, seconds) {
        turn = 0f
        if (isHeld || cams.size < 2 || !started.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
        val turnMs = seconds * 1000L
        val startedAt = SystemClock.uptimeMillis()
        val bar = launch {
            while (true) withFrameMillis { turn = ((SystemClock.uptimeMillis() - startedAt) / turnMs.toFloat()).coerceAtMost(1f) }
        }
        delay(turnMs)
        bar.cancel()
        index = next
    }
    var hintRequest by remember { mutableIntStateOf(0) }
    val hints = rememberFading(hintRequest, isKept = isHeld)
    // Choosing a camera holds it: it stays until OK resumes cycling
    fun step(by: Int) {
        index = (index + by + cams.size) % cams.size
        isHeld = true
        hintRequest++
    }
    // 3 or 5 seconds, changed here as in Settings, and kept for next time
    fun setSeconds(to: Int) {
        seconds = to
        Cam.setCycleSeconds(ctx, to)
        hintRequest++
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(focus).focusable()
            .onKeyEvent { keyEvent ->
                val isDown = keyEvent.type == KeyEventType.KeyDown
                when (keyEvent.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.MediaPlayPause -> {
                        if (!isDown) { isHeld = !isHeld; hintRequest++ }
                    }
                    Key.MediaPlay -> if (!isDown) isHeld = false
                    Key.MediaPause -> if (!isDown) isHeld = true
                    Key.DirectionRight -> if (isDown) step(1)
                    Key.DirectionLeft -> if (isDown) step(-1)
                    Key.DirectionUp -> if (isDown) setSeconds(5)
                    Key.DirectionDown -> if (isDown) setSeconds(3)
                    else -> return@onKeyEvent false
                }
                true
            }
            // a phone: a tap holds or resumes
            .pointerInput(Unit) { detectTapGestures { isHeld = !isHeld; hintRequest++ } },
    ) {
        if (started.isAtLeast(Lifecycle.State.STARTED)) {
            // the shown camera drawn last, over the next one, which plays silent and unseen; keyed by camera, so
            // each keeps its stream as it moves from next to shown
            // The sub stream: the next camera must already be playing for a switch to show it at once, and two main
            // streams together (a C510's is 2K) are more than a TV box or the camera may manage. For a few seconds full
            // screen the sub stream is enough; to watch one closely, open it from the cameras
            // Held, only the one shown plays: a hold can last all night. Cycling, the one before plays too, so ◀ is as
            // quick as ▶; with three cameras or fewer, none is ever stopped and started again at a switch
            val previous = (index - 1 + cams.size) % cams.size
            for (i in (if (isHeld) listOf(index) else listOf(previous, next, index)).distinct()) key(cams[i].getStreamUrl(false)) {
                val isShown = i == index
                LiveVideo(
                    // the next one in a dot, unseen: an opaque video view isn't hidden by a see-through layer, and
                    // covered what's shown, its loader included. It keeps playing, and fills the screen on its turn
                    cams[i], hd = false,
                    (if (isShown) Modifier.fillMaxSize() else Modifier.size(1.dp)).zIndex(if (isShown) 1f else 0f).alpha(if (isShown) 1f else 0f),
                    muted = !isShown || !cams[i].isSoundOn, isFitted = true,
                )
            }
        }
        val edge = Modifier.zIndex(2f).windowInsetsPadding(WindowInsets.safeDrawing)
        val position = if (cams.size > 1) "  ·  ${index + 1} of ${cams.size}" else ""
        StatusLabel(
            // a phone has the time on its own button: shown again here, the tag ran into it
            cams[index].name + position + if (isHeld) "  ·  Held" else if (cams.size > 1 && isTv) "  ·  Every $seconds s" else "",
            if (isHeld) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
            Modifier.align(Alignment.TopStart).then(edge).padding(if (isTv) 48.dp else 16.dp),
        )
        if (cams.size > 1 && !isHeld) {
            Box(Modifier.align(Alignment.BottomStart).zIndex(2f).fillMaxWidth().height(4.dp)) {
                val barColor = MaterialTheme.colorScheme.primary
                Box(Modifier.fillMaxSize().drawBehind { drawRect(barColor, size = size.copy(width = size.width * turn)) })
            }
        }
        Row(
            Modifier.align(Alignment.BottomStart).then(edge)
                .padding(start = if (isTv) 48.dp else 16.dp, bottom = if (isTv) 27.dp else 16.dp).alpha(hints),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (isTv) {
                KeyHint("OK", if (isHeld) "Resume cycling" else "Hold this camera")
                if (cams.size > 1) KeyHint("◀ ▶", "Choose a camera")
                if (cams.size > 1) KeyHint("▲ ▼", "5 or 3 seconds")
                KeyHint("Back", "Cameras")
            } else {
                KeyHint("Tap", if (isHeld) "Resume cycling" else "Hold this camera")
            }
        }
        // a phone has no ▲ ▼: a button for the time, always there, as a hint fades
        if (!isTv && cams.size > 1) {
            FilledTonalButton(
                { setSeconds(if (seconds == 5) 3 else 5) },
                Modifier.align(Alignment.TopEnd).then(edge).padding(16.dp),
            ) { Text("Every $seconds s") }
        }
    }
}

/** The screen stays on while cameras play here, as it does full screen. */
@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

/** Fully shown for 3 seconds after each request, then fading out; isKept keeps it shown. */
@Composable
private fun rememberFading(request: Int, isKept: Boolean = false): Float {
    val shown = remember { Animatable(1f) }
    LaunchedEffect(request, isKept) {
        shown.snapTo(1f)
        if (isKept) return@LaunchedEffect
        delay(3000)
        shown.animateTo(0f, tween(500))
    }
    return shown.value
}
