package com.leviknet.vpn.ui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Path
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.leviknet.vpn.LevikVpnApplication
import com.leviknet.vpn.R
import com.leviknet.vpn.vpn.VpnConnectionState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** Only the glass disc is interactive. The surrounding artwork never takes a scroll gesture. */
@Composable
internal fun ConnectionDial(
    state: VpnConnectionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    statusOverride: String? = null,
) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val waiting = state == VpnConnectionState.CONNECTING || state == VpnConnectionState.RECONNECTING
    val moving = waiting || state == VpnConnectionState.STOPPING
    val target = when (state) {
        VpnConnectionState.CONNECTED -> 1f
        VpnConnectionState.CONNECTING, VpnConnectionState.RECONNECTING -> .54f
        VpnConnectionState.STOPPING -> .25f
        VpnConnectionState.PAUSED -> .03f
        VpnConnectionState.ERROR, VpnConnectionState.LOCKDOWN -> .10f
        VpnConnectionState.DISCONNECTED -> 0f
    }
    val label = stringResource(R.string.content_power_button)
    val status = stringResource(
        when (state) {
            VpnConnectionState.DISCONNECTED -> R.string.status_disconnected
            VpnConnectionState.CONNECTING -> R.string.status_connecting
            VpnConnectionState.CONNECTED -> R.string.status_connected
            VpnConnectionState.RECONNECTING -> R.string.status_reconnecting
            VpnConnectionState.PAUSED -> R.string.vpn_notification_paused_chronometer
            VpnConnectionState.STOPPING -> R.string.status_stopping
            VpnConnectionState.ERROR -> R.string.status_error
            VpnConnectionState.LOCKDOWN -> R.string.status_lockdown
        },
    )
    val action = when (state) {
        VpnConnectionState.DISCONNECTED -> stringResource(R.string.ui_connect)
        VpnConnectionState.CONNECTING, VpnConnectionState.RECONNECTING -> stringResource(R.string.status_connecting_cancel)
        VpnConnectionState.CONNECTED -> stringResource(R.string.vpn_notification_disconnect)
        VpnConnectionState.PAUSED -> stringResource(R.string.resume_vpn_btn)
        VpnConnectionState.ERROR, VpnConnectionState.LOCKDOWN -> stringResource(R.string.problem_action_connect)
        VpnConnectionState.STOPPING -> null
    }
    val view = LocalView.current
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    var visible by remember { mutableStateOf(false) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val power = (LocalContext.current.applicationContext as? LevikVpnApplication)?.container?.powerState
    val saver = power?.powerSave?.collectAsStateWithLifecycle()?.value == true
    val interactive = power?.interactive?.collectAsStateWithLifecycle()?.value != false
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val animate = visible && lifecycle == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused &&
        interactive && !saver && durationScale > 0f && ValueAnimator.areAnimatorsEnabled()
    val motion = remember { DialMotion() }
    val energy by animateFloatAsState(target, if (animate) tween(900) else snap(), label = "Ribbon")
    val face by animateFloatAsState(target, if (animate) tween(420) else snap(), label = "Glass")
    val currentTarget by rememberUpdatedState(target)
    LaunchedEffect(target) {
        motion.nudge()
    }
    LaunchedEffect(animate, interactions) {
        motion.clearPress()
        if (animate) interactions.interactions.collect { event ->
            when (event) {
                is PressInteraction.Press -> motion.press()
                is PressInteraction.Cancel, is PressInteraction.Release -> motion.release()
                else -> Unit
            }
        }
    }
    LaunchedEffect(animate, moving, durationScale) {
        if (!animate) return@LaunchedEffect
        var previous = withInfiniteAnimationFrameNanos { it }
        while (isActive) {
            // Idle silk drifts slowly (~15–18 FPS). Keep full display cadence for the
            // progress arc, touch ripple, and state glow transitions.
            val idleDelayMs = connectionDialFrameDelayMs(
                moving = moving,
                responding = motion.responding,
                energyDelta = abs(energy - currentTarget),
            )
            if (idleDelayMs > 0L) {
                withTimeoutOrNull(idleDelayMs) { motion.awaitWake() }
            }
            val now = withInfiniteAnimationFrameNanos { it }
            val maxDt = if (idleDelayMs > 0L) .12f else .075f
            val dt = ((now - previous) / 1_000_000_000f).coerceIn(0f, maxDt) / durationScale
            previous = now
            motion.advance(dt, energy, moving)
        }
    }

    val ribbon = remember(dark) { Ribbon(dark) }
    BoxWithConstraints(
        modifier = modifier.fillMaxWidth().height(268.dp).onVisibilityChanged(minFractionVisible = .1f) { visible = it },
        contentAlignment = Alignment.Center,
    ) {
        val diameter = minOf(maxHeight, maxWidth) * (186f / 268f)
        Spacer(Modifier.matchParentSize().dialAtmosphere(dark) { if (animate) energy else target })
        // The moving mesh has its own display list. Its clock only invalidates this draw pass.
        Canvas(Modifier.matchParentSize().graphicsLayer()) {
            val amount = if (animate) energy else target
            scale(size.width / 412f, size.height / 268f, Offset.Zero) {
                drawIntoCanvas { ribbon.draw(it.nativeCanvas, motion.phase, amount, motion.touchAge, motion.depth) }
            }
        }
        Spacer(
            Modifier.size(minOf(maxHeight, maxWidth))
                .orbit(dark, moving, motion, { if (animate) face else target }, { focused }),
        )
        Spacer(
            Modifier.size(diameter)
                .clip(CircleShape)
                .semantics {
                    contentDescription = label
                    stateDescription = statusOverride ?: status
                }
                .clickable(
                    interactionSource = interactions,
                    indication = null,
                    enabled = enabled && state != VpnConnectionState.STOPPING,
                    role = Role.Button,
                    onClickLabel = action,
                ) {
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onClick()
                }
                .glassDisc(state, dark, { if (animate) face else target }, { motion.depth }),
        )
    }
}

/** Elliptical falloff fades fully before the top and bottom of the available space. */
private fun Modifier.dialAtmosphere(dark: Boolean, energy: () -> Float) = drawWithCache {
    val origin = Offset(206f, 134f)
    fun halo(tint: Color) = Brush.radialGradient(
        0f to tint.copy(alpha = .26f),
        .56f to tint.copy(alpha = .105f),
        .82f to tint.copy(alpha = .058f),
        .95f to tint.copy(alpha = .009f),
        1f to tint.copy(alpha = 0f),
        center = origin, radius = 134f,
    )
    val idle = halo(if (dark) Color(0xFF41699A) else Color(0xFF6899EB))
    val active = halo(if (dark) Color(0xFF1E65CF) else Color(0xFF4597FF))
    onDrawBehind {
        val amount = energy()
        clipRect {
            scale(size.width / 412f, size.height / 268f, Offset.Zero) {
                scale(2.8f, 1f, origin) {
                    if (amount < 1f) drawCircle(idle, 134f, origin, alpha = 1f - amount)
                    if (amount > 0f) drawCircle(active, 134f, origin, alpha = amount)
                }
            }
        }
    }
}

private fun smooth(t: Float): Float {
    val v = t.coerceIn(0f, 1f)
    return v * v * (3f - 2f * v)
}

internal const val CONNECTION_DIAL_IDLE_FRAME_DELAY_MS = 56L

internal fun connectionDialFrameDelayMs(
    moving: Boolean,
    responding: Boolean,
    energyDelta: Float,
): Long = if (moving || responding || energyDelta >= 0.005f) 0L else CONNECTION_DIAL_IDLE_FRAME_DELAY_MS

/** Draw-only time. No per-frame composition, and the clock does not jump after a dialog. */
private class DialMotion {
    var phase by mutableFloatStateOf(.58f)
    var rotation by mutableFloatStateOf(0f)
    var touchAge by mutableFloatStateOf(2f)
    var depth by mutableFloatStateOf(0f)
    private var releasedAt = 0f
    private val wake = Channel<Unit>(Channel.CONFLATED)
    val responding get() = touchAge < 1f

    suspend fun awaitWake() {
        wake.receive()
    }

    fun nudge() {
        wake.trySend(Unit)
    }

    fun press() {
        touchAge = 0f
        releasedAt = Float.POSITIVE_INFINITY
        wake.trySend(Unit)
    }

    fun release() {
        releasedAt = touchAge.coerceAtLeast(.115f)
        wake.trySend(Unit)
    }

    fun clearPress() {
        touchAge = 2f
        depth = 0f
        releasedAt = 0f
    }

    fun advance(dt: Float, energy: Float, moving: Boolean) {
        phase += dt * (.51f + .26f * energy + if (moving) .36f else 0f)
        if (moving) rotation = (rotation + dt * 240f) % 360f
        if (responding || depth > 0f) {
            touchAge += dt
            depth = smooth(touchAge / .115f) * (1f - smooth((touchAge - releasedAt) / .22f))
        }
    }
}

private fun Modifier.orbit(
    dark: Boolean,
    moving: Boolean,
    motion: DialMotion,
    light: () -> Float,
    focused: () -> Boolean,
) = drawWithCache {
    val origin = Offset(134f, 134f)
    val unit = size.minDimension / 268f
    val glow = Brush.radialGradient(
        0f to Color(0x001B7BFF), .59f to Color(0xB32794FF), .69f to Color(0xAF248BFF),
        .75f to Color(0x58258CFF), .83f to Color(0x332D8DFF), 1f to Color(0x002E91FF),
        center = origin, radius = 134f,
    )
    val bloom = Brush.radialGradient(
        .64f to Color(0x0052BEFF), .69f to Color(0xAD4CB3FF), .75f to Color(0x0052BEFF),
        center = origin, radius = 134f,
    )
    val marks = List(240) { i ->
        val theta = (i / 2) * (PI / 60)
        val radius = if (i % 2 == 0) 113.8f else 118.5f
        origin + Offset(cos(theta).toFloat() * radius, sin(theta).toFloat() * radius)
    }
    val tickColor = if (dark) Color(0x60AAD7FF) else Color(0x661469DA)
    val arc = Stroke(3f, cap = StrokeCap.Round)
    val outline = Stroke(1f)
    val focusStroke = Stroke(2.5f)
    onDrawBehind {
        scale(unit, pivot = Offset.Zero) {
            val amount = light()
            drawCircle(glow, 134f, origin, alpha = .20f + .70f * amount)
            drawCircle(bloom, 134f, origin, alpha = .15f + .85f * amount)
            drawCircle(if (dark) Color(0x5090CAFF) else Color(0x556691CF), 107f, origin, style = outline)
            drawPoints(marks, PointMode.Lines, tickColor, strokeWidth = .85f)
            if (moving) {
                drawArc(
                    if (dark) Color(0xFF8FDCFF) else Color(0xFF2371EB),
                    motion.rotation - 225f, 164f, false, Offset(27f, 27f), Size(214f, 214f), style = arc,
                )
            }
            if (focused()) {
                drawCircle(if (dark) Color.White else Color(0xFF084ABE), 99.5f, origin, style = focusStroke)
            }
        }
    }
}

private fun Modifier.glassDisc(
    state: VpnConnectionState,
    dark: Boolean,
    light: () -> Float,
    depth: () -> Float,
) = drawWithCache {
    val mid = Offset(93f, 93f)
    val unit = size.minDimension / 186f
    val rim = Brush.sweepGradient(
        listOf(
            Color(0xFF064EAF), Color(0xFF67CDFF), Color.White, Color(0xFF2BA4FF),
            Color(0xFF064399), Color(0xFF42BAFF), Color(0xFFE0FFFF), Color(0xFF52B9FF),
            Color(0xFF378AFF), Color(0xFF9BE4FF), Color(0xFF3184EF), Color(0xFF064EAF),
        ),
        center = mid,
    )
    val lens = Brush.linearGradient(
        0f to Color(0xFF3293FE), .37f to Color(0xFF052D78), .65f to Color(0xFF00173C), 1f to Color(0xFF0C84FF),
        start = Offset(47f, 11f), end = Offset(138f, 174f),
    )
    val shade = Brush.linearGradient(
        listOf(Color(0xFF2C4C77), Color(0xFF09172E)), Offset(93f, 0f), Offset(93f, 186f),
    )
    val inset = Brush.radialGradient(
        .90f to Color(0x007FDAFF), .97f to Color(0x337FDAFF), 1f to Color(0xE67FDAFF),
        center = mid, radius = 91f,
    )
    val face = Brush.linearGradient(
        listOf(Color(0xFF1064DE), Color(0xFF073585)), Offset(29f, 16f), Offset(121f, 139f),
    )
    val reflected = Brush.radialGradient(
        0f to Color(0xFF68D1FF), .24f to Color(0xBD399BFF), .93f to Color(0x00399BFF),
        center = Offset(79f, 2f), radius = 111f,
    )
    val lower = Brush.radialGradient(
        0f to Color(0xFF26BAFF), .52f to Color(0xFF0A71FB), .90f to Color(0x000A71FB),
        center = Offset(112f, 196f), radius = 123f,
    )
    val idle = Brush.radialGradient(
        0f to Color(0xFF355070), .45f to Color(0xFF20344F), 1f to Color(0xFF0C1422),
        center = Offset(87f, 6f), radius = 123f,
    )
    val edge = Brush.radialGradient(
        .72f to Color(0x00238AFF), .94f to Color(0x4C238AFF), 1f to Color(0xBA54BDFE),
        center = mid, radius = 83f,
    )
    val highlight = Brush.verticalGradient(
        listOf(Color(0xCCDCFAFF), Color(0x4090C8FF), Color(0x8838B6FF)), 10f, 176f,
    )
    val shadow = Brush.radialGradient(
        listOf(Color(0x4C99DBFF), Color(0x0099DBFF)), mid, 44f,
    )
    val hairline = Stroke(1.25f)
    val glyph = Stroke(5.2f, cap = StrokeCap.Round)
    onDrawBehind {
        scale(unit, pivot = Offset.Zero) {
            val amount = light()
            val press = depth()
            scale(1f - press * .062f, pivot = mid) {
                drawCircle(rim, 93f, mid, alpha = .40f + .60f * amount)
                drawCircle(lens, 91f, mid)
                drawCircle(shade, 91f, mid, alpha = 1f - amount)
                drawCircle(inset, 91f, mid, alpha = .42f + .58f * amount)
                drawCircle(face, 83f, mid)
                drawCircle(reflected, 83f, mid)
                drawCircle(lower, 83f, mid)
                drawCircle(idle, 83f, mid, alpha = 1f - amount)
                drawCircle(edge, 83f, mid, alpha = .19f + .81f * amount)
                drawCircle(highlight, 83f, mid, alpha = .34f + .66f * amount, style = hairline)
                drawCircle(shadow, 44f, mid)
                if (press > 0) drawCircle(Color.White, 90f, mid, alpha = press * .14f)
                val ink = lerp(Color(0xFF81BEFF), Color.White, amount)
                drawSymbol(state, glyph, if (dark) ink else lerp(ink, Color.White, .12f))
            }
        }
    }
}

private fun DrawScope.drawSymbol(state: VpnConnectionState, stroke: Stroke, color: Color) {
    when (state) {
        VpnConnectionState.CONNECTING, VpnConnectionState.RECONNECTING -> {
            drawLine(Color.White, Offset(77f, 77f), Offset(109f, 109f), stroke.width, StrokeCap.Round)
            drawLine(Color.White, Offset(77f, 109f), Offset(109f, 77f), stroke.width, StrokeCap.Round)
        }
        VpnConnectionState.PAUSED -> {
            val amber = Color(0xFFFFBF65)
            drawLine(amber, Offset(80f, 76f), Offset(80f, 110f), 5f, StrokeCap.Round)
            drawLine(amber, Offset(80f, 76f), Offset(109f, 93f), 5f, StrokeCap.Round)
            drawLine(amber, Offset(80f, 110f), Offset(109f, 93f), 5f, StrokeCap.Round)
        }
        VpnConnectionState.ERROR, VpnConnectionState.LOCKDOWN -> {
            drawArc(color, 0f, 322f, false, Offset(69f, 69f), Size(48f, 48f), style = stroke)
            drawLine(color, Offset(98f, 80f), Offset(114f, 80f), stroke.width, StrokeCap.Round)
            drawLine(color, Offset(114f, 64f), Offset(114f, 80f), stroke.width, StrokeCap.Round)
        }
        VpnConnectionState.DISCONNECTED, VpnConnectionState.CONNECTED, VpnConnectionState.STOPPING -> {
            drawArc(color, -53f, 286f, false, Offset(69f, 71f), Size(48f, 48f), style = stroke)
            drawLine(color, Offset(93f, 66f), Offset(93f, 93f), stroke.width, StrokeCap.Round)
        }
    }
}

/**
 * Four silk surfaces in the prototype's 412 x 268 coordinate space. Each edge is a pair of
 * cubic curves. The tiny generated weave holds only the cross-section of a thread bundle.
 * The actual folds, perspective, illumination and touch wave are evaluated on the mesh.
 */
private class Ribbon(private val dark: Boolean) {
    private companion object {
        const val COLUMNS = 48
        const val ROWS = 8
        const val STRIDE = COLUMNS + 1
        const val VERTICES = STRIDE * (ROWS + 1)
    }

    private class Sheet(
        top: IntArray,
        bottom: IntArray,
        val fold: Float,
        val shift: Float,
        val strength: Float,
    ) {
        val upper = FloatArray(STRIDE) { bezier(top, it.toFloat() / COLUMNS) }
        val lower = FloatArray(STRIDE) { bezier(bottom, it.toFloat() / COLUMNS) }

        private fun bezier(p: IntArray, u: Float): Float {
            val k = if (u < .5f) 0 else 3
            val t = if (k == 0) 2 * u else 2 * u - 1
            val r = 1 - t
            return r * r * r * p[k] + 3 * r * r * t * p[k + 1] + 3 * r * t * t * p[k + 2] + t * t * t * p[k + 3]
        }
    }

    private val sheets = arrayOf(
        Sheet(intArrayOf(153, 205, 245, 206, 167, 210, 150), intArrayOf(111, 120, 204, 202, 200, 182, 117), 16f, 2.1f, .37f),
        Sheet(intArrayOf(141, 174, 238, 215, 192, 109, 138), intArrayOf(186, 229, 232, 201, 170, 234, 155), -12f, 1.3f, .51f),
        Sheet(intArrayOf(119, 126, 244, 218, 192, 84, 84), intArrayOf(107, 162, 245, 204, 163, 158, 114), 17f, 3.8f, .53f),
        Sheet(intArrayOf(90, 94, 233, 206, 179, 43, 51), intArrayOf(145, 162, 256, 213, 170, 99, 124), -8f, .15f, 1f),
    )
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val mesh = FloatArray(2 * VERTICES)
    private val colors = IntArray(VERTICES)
    private val lift = FloatArray(ROWS + 1) { sin(PI * it / ROWS).toFloat() }
    private val upper = Path()
    private val lower = Path()
    private val cyan = if (dark) 0xFF74DEFF.toInt() else 0xFF226DCA.toInt()
    private val azure = if (dark) 0xFF1989FF.toInt() else 0xFF307ED8.toInt()
    private val silkEdge = if (dark) 0xFF55B6FF.toInt() else 0xFF4979D5.toInt()
    private val weave = Bitmap.createBitmap(
        IntArray(128) { i ->
            val v = i / 127f
            // Fine filaments over a translucent blue body, with a second sheen below the crest.
            val thread = .87f + .08f * sin(i * 1.93f) + .05f * sin(i * .49f)
            val highlight = (v - .22f) / .12f
            val intensity = if (dark) {
                .32f + .44f * exp(-v * 6) + .16f * exp((v - 1) * 9) + .12f * exp(-highlight * highlight)
            } else {
                .18f + .4f * exp(-v * 7) + .13f * exp((v - 1) * 9)
            }
            val rgb = when {
                !dark -> 0x3074D6
                i < 4 -> 0x59D8FF
                v < .42f -> 0x168DFF
                v < .55f -> 0x1767FF
                else -> 0x2946FF
            }
            ((intensity * thread * 255).toInt() shl 24) or rgb
        },
        1, 128, Bitmap.Config.ARGB_8888,
    )
    // Soft light around each moving edge. The profile is generated once and shared by all sheets.
    private val haze = Bitmap.createBitmap(
        IntArray(64) { i ->
            val d = (i - 31.5f) / 31.5f
            val alpha = .21f * exp(-5f * d * d) + .37f * exp(-90f * d * d)
            ((alpha * 255).toInt() shl 24) or (azure and 0xFFFFFF)
        },
        1, 64, Bitmap.Config.ARGB_8888,
    )
    private val haloMesh = FloatArray(4 * STRIDE)

    fun draw(canvas: android.graphics.Canvas, t: Float, amount: Float, age: Float, held: Float) {
        val amplitude = 4.2f + amount * 6.2f
        val power = (.24f + .64f * amount) * (1f - .035f * cos(.92f * t)) + .06f * held
        val front = 64f + age * 247f
        val impulse = smooth(age / .14f) * (1f - smooth((age - .45f) / .55f))
        for (sheet in sheets) {
            val phase = sheet.shift
            val opacity = sheet.strength * if (dark) .96f else .54f
            upper.rewind()
            lower.rewind()
            for (i in 0..COLUMNS) {
                val u = i.toFloat() / COLUMNS
                val x = u * 432f - 10f
                val distance = (abs(x - 206f) - front) / 36f
                val hit = if (impulse > 0) impulse * exp(-distance * distance) else 0f
                val breath = .78f * sin(t - 6.8f * u + phase * .36f) + .44f * sin(9.2f * u + t * .62f + phase * .72f)
                val plane = amplitude * breath - hit * (11f - 6f * distance) + held * 3.6f + 7f * (1f - amount)
                val top = sheet.upper[i] + plane + .39f * amplitude * sin(t * .72f + u * 7.7f + phase)
                val bottom = sheet.lower[i] + plane - .64f * amplitude * cos(t * .81f - u * 6f + phase) - hit * 3f
                val fold = sheet.fold * (.76f * sin(u * 6.2f + t * .64f + phase) + .35f)
                val depth = 8f * cos(t * .56f - 5.8f * u + phase) + 10f * sin(u * 3.4f + phase * 1.2f)
                val twist = 12f * sin(u * 6.1f + t * .66f + phase)
                val shine = power * (.775f + .115f * cos(u * 12f - t * 1.35f)) + hit * .66f
                val tint = ((255f * opacity * shine).toInt().coerceIn(0, 255) shl 24) or 0xFFFFFF
                for (j in 0..ROWS) {
                    val v = j.toFloat() / ROWS
                    val index = j * STRIDE + i
                    val z = depth * (2f * v - 1f) + twist * lift[j]
                    val y = top + (bottom - top) * v + fold * lift[j]
                    mesh[index * 2] = x
                    mesh[index * 2 + 1] = 134f + (y - 134f) * 730f / (730f - z)
                    colors[index] = tint
                }
                upper.vertex(i, x, mesh[2 * i + 1])
                lower.vertex(i, x, mesh[2 * (ROWS * STRIDE + i) + 1])
            }
            paint.style = Paint.Style.FILL
            paint.color = android.graphics.Color.WHITE
            canvas.drawBitmapMesh(weave, COLUMNS, ROWS, mesh, 0, colors, 0, paint)
            illuminate(canvas, 0, 20f)
            paint.alpha = 85
            illuminate(canvas, ROWS, 12f)
            paint.style = Paint.Style.STROKE
            val strength = opacity * power
            stroke(canvas, upper, cyan, 1.25f, .99f * strength)
            stroke(canvas, lower, silkEdge, 1f, .57f * strength)
        }
    }

    private fun illuminate(canvas: android.graphics.Canvas, row: Int, radius: Float) {
        for (i in 0..COLUMNS) {
            val point = 2 * (row * STRIDE + i)
            haloMesh[2 * i] = mesh[point]
            haloMesh[2 * i + 1] = mesh[point + 1] - radius
            haloMesh[2 * (i + STRIDE)] = mesh[point]
            haloMesh[2 * (i + STRIDE) + 1] = mesh[point + 1] + radius
        }
        canvas.drawBitmapMesh(haze, COLUMNS, 1, haloMesh, 0, colors, 0, paint)
    }

    private fun Path.vertex(i: Int, x: Float, y: Float) {
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }

    private fun stroke(canvas: android.graphics.Canvas, path: Path, color: Int, width: Float, alpha: Float) {
        paint.color = color
        paint.alpha = (alpha * 255).toInt().coerceIn(0, 255)
        paint.strokeWidth = width
        canvas.drawPath(path, paint)
    }
}
