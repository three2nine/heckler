package dev.stefan.heckler.ui

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stefan.heckler.engine.SettingsStore

/** Design tokens for heckler's liquid-glass look (dark-first). */
object Hk {
    val Bg = Color(0xFF05070D)
    val Ink = Color(0xFFF4F8FF)
    val InkDim = Color(0xB3E6EEFF)
    val InkFaint = Color(0x80E6EEFF)
    val Accent = Color(0xFF8FD3FF)
    val Accent2 = Color(0xFFB9A7FF)
    val Good = Color(0xFF7EE2B8)
    val Warn = Color(0xFFFFC27A)
    val Danger = Color(0xFFFF6B7A)
    val DarkText = Color(0xFF071120)
    val CardShape = RoundedCornerShape(28.dp)
    val SmallShape = RoundedCornerShape(18.dp)
    val Sans = FontFamily.SansSerif
}

@Composable
fun rememberReduceEffects(): Boolean {
    val s by SettingsStore.flow.collectAsStateWithLifecycle()
    return s.reduceEffects
}

/** Soft aurora / mesh background. Blob motion is disabled when effects are reduced. */
@Composable
fun AuroraBackground(modifier: Modifier = Modifier, animated: Boolean = true) {
    val reduce = rememberReduceEffects()
    val move = animated && !reduce
    val transition = rememberInfiniteTransition(label = "aurora")
    val phase by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(16000), RepeatMode.Reverse), label = "phase"
    )
    val p = if (move) phase else 0.5f
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(listOf(Color(0xFF070B16), Color(0xFF05070D), Color(0xFF0A0918))))
        blob(Offset(w * (0.10f + 0.08f * p), h * (0.08f + 0.03f * p)), w * 0.85f, Hk.Aurora0.copy(alpha = 0.50f))
        blob(Offset(w * (0.98f - 0.06f * p), h * (0.20f + 0.04f * p)), w * 0.70f, Hk.Aurora1.copy(alpha = 0.40f))
        blob(Offset(w * (0.05f + 0.05f * p), h * (0.52f - 0.03f * p)), w * 0.72f, Hk.Aurora2.copy(alpha = 0.26f))
        blob(Offset(w * (0.95f - 0.07f * p), h * (0.72f + 0.03f * p)), w * 0.78f, Hk.Aurora3.copy(alpha = 0.28f))
        blob(Offset(w * (0.40f + 0.10f * p), h * 1.02f), w * 0.85f, Hk.Aurora4.copy(alpha = 0.30f))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.blob(center: Offset, radius: Float, color: Color) {
    drawRect(
        brush = Brush.radialGradient(colors = listOf(color, color.copy(alpha = 0f)), center = center, radius = radius),
        topLeft = Offset(center.x - radius, center.y - radius),
        size = Size(radius * 2f, radius * 2f)
    )
}

private val Hk.Aurora0 get() = Color(0xFF3B56F0)
private val Hk.Aurora1 get() = Color(0xFF8B3DF5)
private val Hk.Aurora2 get() = Color(0xFF1FA8E8)
private val Hk.Aurora3 get() = Color(0xFFE0459A)
private val Hk.Aurora4 get() = Color(0xFF11A894)

/** Static aurora used as the blurred backdrop layer inside glass cards (cache-friendly: never animates). */
@Composable
fun StaticAuroraBackdrop(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(listOf(Color(0xFF0B1226), Color(0xFF090D1C))))
        blob(Offset(w * 0.12f, h * 0.10f), w * 0.95f, Hk.Aurora0.copy(alpha = 0.62f))
        blob(Offset(w * 0.98f, h * 0.25f), w * 0.8f, Hk.Aurora1.copy(alpha = 0.5f))
        blob(Offset(w * 0.05f, h * 0.85f), w * 0.85f, Hk.Aurora2.copy(alpha = 0.34f))
        blob(Offset(w * 0.9f, h * 0.95f), w * 0.8f, Hk.Aurora3.copy(alpha = 0.36f))
    }
}

/**
 * Reusable frosted glass card: translucent frosted layer over a blurred aurora backdrop
 * (RenderEffect blur via Modifier.blur on API 31+), specular sheen, hairline gradient border.
 * Falls back to translucent gradient panels on older APIs or when reduce-effects is on.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    corner: Dp = 28.dp,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    tint: Color = Color.White,
    content: @Composable ColumnScope.() -> Unit
) {
    val reduce = rememberReduceEffects()
    val useBlur = Build.VERSION.SDK_INT >= 31 && !reduce
    val shape = RoundedCornerShape(corner)
    val borderBrush = remember {
        Brush.linearGradient(
            0f to Color.White.copy(alpha = 0.42f),
            0.35f to Color.White.copy(alpha = 0.08f),
            0.7f to Color.White.copy(alpha = 0.10f),
            1f to Color.White.copy(alpha = 0.26f)
        )
    }
    Box(modifier.fillMaxWidth().clip(shape)) {
        if (useBlur) {
            // Cached blur layer: the backdrop is static, only the layer is blurred once per size change.
            Box(Modifier.matchParentSize().blur(28.dp, BlurredEdgeTreatment.Unbounded)) {
                StaticAuroraBackdrop(Modifier.matchParentSize())
            }
        }
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF16203A).copy(alpha = if (useBlur) 0.44f else 0.78f),
                        Color(0xFF0B1122).copy(alpha = if (useBlur) 0.58f else 0.86f)
                    )
                )
            )
        )
        // top specular sheen and soft tint
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to Color.White.copy(alpha = 0.11f),
                    0.18f to Color.Transparent,
                    0.85f to tint.copy(alpha = 0.02f),
                    1f to Color.White.copy(alpha = 0.03f)
                )
            )
        )
        Column(Modifier.fillMaxWidth().padding(contentPadding), content = content)
        Box(Modifier.matchParentSize().border(1.dp, borderBrush, shape))
    }
}

@Composable
fun GlassButton(
    text: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(50)
    val bg: Brush
    val fg: Color
    when {
        danger -> {
            bg = Brush.linearGradient(listOf(Color(0xFFFF7A88), Color(0xFFE1475C)))
            fg = Color.White
        }
        primary -> {
            bg = Brush.linearGradient(listOf(Hk.Accent, Hk.Accent2))
            fg = Hk.DarkText
        }
        else -> {
            bg = Brush.linearGradient(listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.07f)))
            fg = Hk.Ink
        }
    }
    Box(
        modifier
            .clip(shape)
            .background(if (enabled) bg else Brush.linearGradient(listOf(Color.White.copy(alpha = 0.07f), Color.White.copy(alpha = 0.04f))))
            .border(1.dp, Color.White.copy(alpha = if (enabled) 0.28f else 0.10f), shape)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = if (compact) 14.dp else 20.dp, vertical = if (compact) 8.dp else 15.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) fg else Hk.InkFaint,
            fontSize = if (compact) 13.sp else 15.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = Hk.Sans,
            letterSpacing = 0.2.sp,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

@Composable
fun Chip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(50)
    val bg = if (selected) Brush.linearGradient(listOf(Hk.Accent.copy(alpha = 0.9f), Hk.Accent2.copy(alpha = 0.85f))) else Brush.linearGradient(listOf(Color.White.copy(alpha = 0.10f), Color.White.copy(alpha = 0.05f)))
    Box(
        modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, if (selected) Color.White.copy(alpha = 0.5f) else Color.White.copy(alpha = 0.18f), shape)
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = if (selected) Hk.DarkText else Hk.InkDim, fontSize = 12.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
    }
}

/** Small static tag/label, not clickable. */
@Composable
fun Tag(text: String, color: Color = Hk.InkDim, modifier: Modifier = Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.12f)).border(1.dp, color.copy(alpha = 0.28f), RoundedCornerShape(50))
            .padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp, maxLines = 1)
    }
}

@Composable
fun GlassSwitch(checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val thumbOffset by animateDpAsState(if (checked) 22.dp else 2.dp, animationSpec = spring(dampingRatio = 0.72f, stiffness = 500f), label = "switch")
    val bg by animateColorAsState(if (checked) Hk.Accent.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.12f), label = "switchbg")
    Box(
        modifier.width(52.dp).height(32.dp).clip(RoundedCornerShape(50)).background(bg)
            .border(1.dp, Color.White.copy(alpha = 0.3f), RoundedCornerShape(50))
            .clickable { onChange(!checked) }
            .semantics { contentDescription = if (checked) "on" else "off" }
    ) {
        Box(
            Modifier.padding(start = 0.dp).offsetX(thumbOffset).align(Alignment.CenterStart)
                .size(28.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.95f))
        )
    }
}

private fun Modifier.offsetX(x: Dp): Modifier = this.then(Modifier.padding(start = x))

@Composable
fun SliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    enabled: Boolean = true,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Hk.InkDim, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            steps = steps,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = Hk.Ink,
                activeTrackColor = Hk.Accent,
                inactiveTrackColor = Color.White.copy(alpha = 0.14f),
                activeTickColor = Hk.DarkText.copy(alpha = 0.4f),
                inactiveTickColor = Color.White.copy(alpha = 0.25f),
                disabledThumbColor = Hk.InkFaint,
                disabledActiveTrackColor = Hk.InkFaint.copy(alpha = 0.4f),
                disabledInactiveTrackColor = Color.White.copy(alpha = 0.08f)
            ),
            modifier = Modifier.fillMaxWidth().padding(top = 0.dp)
        )
    }
}

@Composable
fun MetricTile(label: String, value: String, sub: String = "", modifier: Modifier = Modifier, accent: Color = Hk.Ink) {
    Column(
        modifier.clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(18.dp)).padding(12.dp)
    ) {
        Text(label, color = Hk.InkFaint, fontSize = 11.sp, letterSpacing = 0.3.sp, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(value, color = accent, fontSize = 20.sp, fontWeight = FontWeight.Light, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (sub.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(sub, color = Hk.InkDim, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun ThinProgress(progress: Float, modifier: Modifier = Modifier, brush: Brush = Brush.horizontalGradient(listOf(Hk.Accent, Hk.Accent2))) {
    val p = progress.coerceIn(0f, 1f)
    Box(modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.10f))) {
        Box(Modifier.fillMaxWidth(p).height(6.dp).clip(RoundedCornerShape(50)).background(brush))
    }
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(9.dp).clip(CircleShape).background(color))
}

@Composable
fun ScreenHeader(title: String, subtitle: String = "", onBack: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.10f))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape).clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Text("‹", color = Hk.Ink, fontSize = 24.sp, fontWeight = FontWeight.Light)
            }
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = Hk.Ink, fontSize = 30.sp, fontWeight = FontWeight.Light, letterSpacing = (-0.3).sp)
            if (subtitle.isNotEmpty()) {
                Text(subtitle, color = Hk.InkDim, fontSize = 13.sp)
            }
        }
        trailing()
    }
}

/** Small line-art circular accent used on the home hero. */
@Composable
fun WaveMark(modifier: Modifier = Modifier, color: Color = Hk.Accent) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        drawCircle(Color.White.copy(alpha = 0.08f), radius = w * 0.46f)
        drawCircle(Brush.linearGradient(listOf(Color.White.copy(alpha = 0.7f), Color.White.copy(alpha = 0.15f))), radius = w * 0.46f, style = Stroke(1.5.dp.toPx()))
        val bars = floatArrayOf(0.24f, 0.5f, 0.86f, 0.0f, 0.56f, 0.3f)
        val bw = w * 0.05f
        val gap = w * 0.035f
        val total = bars.size * bw + (bars.size - 1) * gap
        var x = cx - total / 2f
        bars.forEachIndexed { i, frac ->
            if (frac > 0f) {
                val bh = h * 0.55f * frac
                drawLine(
                    color = if (i == 2) Hk.Ink else color,
                    start = Offset(x + bw / 2f, cy - bh / 2f),
                    end = Offset(x + bw / 2f, cy + bh / 2f),
                    strokeWidth = bw,
                    cap = StrokeCap.Round
                )
            }
            x += bw + gap
        }
    }
}
