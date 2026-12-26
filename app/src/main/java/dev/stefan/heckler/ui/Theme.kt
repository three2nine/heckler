package dev.stefan.heckler.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stefan.heckler.engine.SettingsStore

/**
 * Design tokens for heckler's flat liquid-glass look (dark-first, no color gradients):
 * flat dark background, flat translucent navy cards, flat accent fills and hairline borders.
 */
object Hk {
    val Bg = Color(0xFF05070D)
    val Card = Color(0xFF0E1628)
    val Tile = Color(0xFF152034)
    val Control = Color(0xFF1A2539)
    val Ink = Color(0xFFF4F8FF)
    val InkDim = Color(0xB3E6EEFF)
    val InkFaint = Color(0x80E6EEFF)
    val Accent = Color(0xFF8FD3FF)
    val Accent2 = Color(0xFFB9A7FF)
    val Good = Color(0xFF7EE2B8)
    val Warn = Color(0xFFFFC27A)
    val Danger = Color(0xFFE5485C)
    val DangerText = Color(0xFFFF8D9A)
    val DarkText = Color(0xFF071120)
    val CardShape = RoundedCornerShape(28.dp)
    val Sans = FontFamily.SansSerif
}

@Composable
fun rememberReduceEffects(): Boolean {
    val s by SettingsStore.flow.collectAsStateWithLifecycle()
    return s.reduceEffects
}

/** Flat dark app background — no gradient, no animated mesh. */
@Composable
fun AppBackground(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(Hk.Bg))
}

/**
 * Reusable flat glass card: solid translucent navy panel with a hairline border tinted by
 * [tint]. No color gradients, no blur layer. With reduce-effects on, the card stays fully flat
 * (identical geometry, slightly dimmer border) so GPU work stays minimal during runs.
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
    val shape = RoundedCornerShape(corner)
    val borderColor = if (tint == Color.White) {
        Color.White.copy(alpha = if (reduce) 0.10f else 0.16f)
    } else {
        tint.copy(alpha = if (reduce) 0.26f else 0.38f)
    }
    Box(modifier.fillMaxWidth().clip(shape).background(Hk.Card)) {
        Column(Modifier.fillMaxWidth().padding(contentPadding), content = content)
        Box(Modifier.matchParentSize().border(1.dp, borderColor, shape))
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
    val bg: Color = when {
        !enabled -> Color(0xFF141C2C)
        danger -> Hk.Danger
        primary -> Hk.Accent
        else -> Hk.Control
    }
    val fg: Color = when {
        !enabled -> Hk.InkFaint
        danger -> Color.White
        primary -> Hk.DarkText
        else -> Hk.Ink
    }
    Box(
        modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, Color.White.copy(alpha = if (enabled) 0.20f else 0.07f), shape)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = if (compact) 14.dp else 20.dp, vertical = if (compact) 8.dp else 15.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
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
    Box(
        modifier
            .clip(shape)
            .background(if (selected) Hk.Accent else Hk.Control)
            .border(1.dp, Color.White.copy(alpha = if (selected) 0.30f else 0.14f), shape)
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = if (selected) Hk.DarkText else Hk.InkDim,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1
        )
    }
}

/** Small static tag/label, not clickable (flat translucent tint). */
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
    val bg by animateColorAsState(if (checked) Hk.Accent else Color(0xFF1F2A3E), label = "switchbg")
    Box(
        modifier.width(52.dp).height(32.dp).clip(RoundedCornerShape(50)).background(bg)
            .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(50))
            .clickable { onChange(!checked) }
            .semantics { contentDescription = if (checked) "on" else "off" }
    ) {
        Box(
            Modifier.offsetX(thumbOffset).align(Alignment.CenterStart)
                .size(28.dp).clip(CircleShape).background(if (checked) Hk.DarkText else Color.White.copy(alpha = 0.95f))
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
        modifier.clip(RoundedCornerShape(18.dp)).background(Hk.Tile)
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp)).padding(12.dp)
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

/** Flat progress bar (solid accent fill on a dark track). */
@Composable
fun ThinProgress(progress: Float, modifier: Modifier = Modifier, color: Color = Hk.Accent) {
    val p = progress.coerceIn(0f, 1f)
    Box(modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Color(0xFF1B2538))) {
        Box(Modifier.fillMaxWidth(p).height(6.dp).clip(RoundedCornerShape(50)).background(color))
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
                Modifier.size(40.dp).clip(CircleShape).background(Hk.Control)
                    .border(1.dp, Color.White.copy(alpha = 0.18f), CircleShape).clickable { onBack() },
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

/** Small flat line-art waveform mark used on the home hero. */
@Composable
fun WaveMark(modifier: Modifier = Modifier, color: Color = Hk.Accent) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        drawCircle(Hk.Tile, radius = w * 0.46f)
        drawCircle(Color.White.copy(alpha = 0.30f), radius = w * 0.46f, style = Stroke(1.5.dp.toPx()))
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
