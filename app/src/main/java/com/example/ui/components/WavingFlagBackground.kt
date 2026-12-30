package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Matte, softly waving country flag backdrop rendered behind the Tunnel Dashboard
 * whenever the tunnel is connected to a country.
 *
 * Uses continuous 2-harmonic cloth wave physics across 56 vertical strips with directional
 * fabric fold highlight/shadow shading and a seamless gradient fade into `MaterialTheme.colorScheme.background`.
 */
@Composable
fun WavingFlagBackground(
    regionCode: String,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    val cleanCode = remember(regionCode) { regionCode.trim().uppercase(Locale.US) }
    val showFlag = visible && cleanCode.length == 2 && cleanCode.all { it in 'A'..'Z' }

    AnimatedVisibility(
        visible = showFlag,
        enter = fadeIn(animationSpec = tween(durationMillis = 700)),
        exit = fadeOut(animationSpec = tween(durationMillis = 450)),
        modifier = modifier,
    ) {
        val cs = MaterialTheme.colorScheme
        val isDark = cs.background.luminance() < 0.5f
        val flagPattern = remember(cleanCode) { FlagPaletteRegistry.resolve(cleanCode) }

        val infinite = rememberInfiniteTransition(label = "waving_flag_cloth")
        val phase by infinite.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 4400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "flag_wave_phase",
        )

        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                if (w <= 0f || h <= 0f) return@Canvas

                // Render flag across upper ~64% of viewport so it sits heroically behind the connect orb
                val flagTop = -h * 0.03f
                val flagHeight = h * 0.66f
                val strips = 56
                val stripW = (w / strips) + 1.5f
                val baseAlpha = if (isDark) 0.25f else 0.21f
                val primaryAmp = flagHeight * 0.032f
                val secondaryAmp = flagHeight * 0.012f

                for (i in 0 until strips) {
                    val u = i.toFloat() / (strips - 1).toFloat() // 0..1 across width
                    val x = i * (w / strips)
                    val flutterScale = 0.28f + 0.72f * u

                    val angle1 = (u * 2.15f * PI.toFloat()) - phase
                    val angle2 = (u * 4.30f * PI.toFloat()) - (phase * 1.45f)
                    val dy = (sin(angle1) * primaryAmp + sin(angle2) * secondaryAmp) * flutterScale
                    val slope = (cos(angle1) * 0.72f + cos(angle2) * 0.28f) * flutterScale

                    val stripTop = flagTop + dy
                    drawFlagStrip(
                        pattern = flagPattern,
                        u = u,
                        x = x,
                        top = stripTop,
                        width = stripW,
                        height = flagHeight,
                        alpha = baseAlpha,
                    )

                    // Cloth fold lighting: crisp matte highlight on crests, subtle velvet shadow in troughs
                    if (slope > 0f) {
                        val hiAlpha = (slope * if (isDark) 0.09f else 0.14f).coerceIn(0f, 0.18f)
                        drawRect(
                            color = Color.White.copy(alpha = hiAlpha),
                            topLeft = Offset(x, stripTop),
                            size = Size(stripW, flagHeight),
                        )
                    } else {
                        val shAlpha = (-slope * if (isDark) 0.16f else 0.10f).coerceIn(0f, 0.22f)
                        drawRect(
                            color = Color.Black.copy(alpha = shAlpha),
                            topLeft = Offset(x, stripTop),
                            size = Size(stripW, flagHeight),
                        )
                    }
                }

                // Matte atmospheric veil + smooth vertical blend into the theme background
                drawRect(
                    brush = Brush.verticalGradient(
                        0.00f to cs.background.copy(alpha = if (isDark) 0.26f else 0.22f),
                        0.32f to cs.background.copy(alpha = if (isDark) 0.34f else 0.32f),
                        0.56f to cs.background.copy(alpha = 0.86f),
                        0.72f to cs.background,
                        1.00f to cs.background,
                    ),
                    topLeft = Offset.Zero,
                    size = size,
                )

                // Soft lateral vignette so edges feel frosted and matte
                drawRect(
                    brush = Brush.horizontalGradient(
                        0.00f to cs.background.copy(alpha = 0.38f),
                        0.18f to Color.Transparent,
                        0.82f to Color.Transparent,
                        1.00f to cs.background.copy(alpha = 0.38f),
                    ),
                    topLeft = Offset.Zero,
                    size = size,
                )
            }
        }
    }
}

private sealed class FlagPattern {
    data class HorizontalStripes(val stripes: List<Pair<Color, Float>>) : FlagPattern()
    data class VerticalStripes(val stripes: List<Pair<Color, Float>>) : FlagPattern()
    data class NordicCross(
        val field: Color,
        val cross: Color,
        val fimbriation: Color? = null,
    ) : FlagPattern()
    data class CenterDisc(
        val field: Color,
        val disc: Color,
        val discRadiusRatio: Float = 0.27f,
        val centerOffsetX: Float = 0.50f,
    ) : FlagPattern()
    data class CenterCross(
        val field: Color,
        val cross: Color,
    ) : FlagPattern()
    data class CantonStripes(
        val stripeA: Color,
        val stripeB: Color,
        val stripeCount: Int,
        val cantonColor: Color,
        val cantonWidth: Float = 0.40f,
        val cantonHeight: Float = 0.54f,
    ) : FlagPattern()
    data class UnionJack(val isBlueEnsign: Boolean = false) : FlagPattern()
    data class CanadaLeaf(val sideRed: Color, val centerWhite: Color) : FlagPattern()
    data class TurkeyCrescent(val fieldRed: Color) : FlagPattern()
    data class UaeBars(val hoistRed: Color, val topGreen: Color, val midWhite: Color, val botBlack: Color) : FlagPattern()
    data class CzechTriangle(val topWhite: Color, val botRed: Color, val triangleBlue: Color) : FlagPattern()
    data class BrazilDiamond(val fieldGreen: Color, val diamondYellow: Color, val globeBlue: Color) : FlagPattern()
    data class GreeceStripes(val blue: Color, val white: Color) : FlagPattern()
    data class SouthKorea(val white: Color, val red: Color, val blue: Color) : FlagPattern()
}

private fun DrawScope.drawFlagStrip(
    pattern: FlagPattern,
    u: Float,
    x: Float,
    top: Float,
    width: Float,
    height: Float,
    alpha: Float,
) {
    when (pattern) {
        is FlagPattern.HorizontalStripes -> {
            var yCursor = top
            for ((color, weight) in pattern.stripes) {
                val segH = height * weight
                drawRect(
                    color = color.copy(alpha = alpha),
                    topLeft = Offset(x, yCursor),
                    size = Size(width, segH + 1f),
                )
                yCursor += segH
            }
        }
        is FlagPattern.VerticalStripes -> {
            var uAcc = 0f
            var chosen = pattern.stripes.last().first
            for ((color, weight) in pattern.stripes) {
                uAcc += weight
                if (u <= uAcc + 0.0001f) {
                    chosen = color
                    break
                }
            }
            drawRect(
                color = chosen.copy(alpha = alpha),
                topLeft = Offset(x, top),
                size = Size(width, height),
            )
        }
        is FlagPattern.NordicCross -> {
            drawRect(pattern.field.copy(alpha = alpha), Offset(x, top), Size(width, height))
            val inVertOuter = u in 0.27f..0.41f
            val inVertInner = u in 0.30f..0.38f
            val fimb = pattern.fimbriation
            if (fimb != null) {
                if (inVertOuter) {
                    drawRect(fimb.copy(alpha = alpha), Offset(x, top), Size(width, height))
                } else {
                    drawRect(fimb.copy(alpha = alpha), Offset(x, top + height * 0.38f), Size(width, height * 0.24f))
                }
            }
            if (inVertInner) {
                drawRect(pattern.cross.copy(alpha = alpha), Offset(x, top), Size(width, height))
            } else {
                drawRect(pattern.cross.copy(alpha = alpha), Offset(x, top + height * 0.42f), Size(width, height * 0.16f))
            }
        }
        is FlagPattern.CenterDisc -> {
            drawRect(pattern.field.copy(alpha = alpha), Offset(x, top), Size(width, height))
            val aspect = 1.6f
            val dx = (u - pattern.centerOffsetX) * aspect
            val r = pattern.discRadiusRatio
            if (abs(dx) < r) {
                val halfChord = kotlin.math.sqrt((r * r - dx * dx).coerceAtLeast(0f))
                val yStart = top + height * (0.5f - halfChord)
                val segH = height * (halfChord * 2f)
                drawRect(pattern.disc.copy(alpha = alpha), Offset(x, yStart), Size(width, segH))
            }
        }
        is FlagPattern.CenterCross -> {
            drawRect(pattern.field.copy(alpha = alpha), Offset(x, top), Size(width, height))
            if (u in 0.43f..0.57f) {
                drawRect(pattern.cross.copy(alpha = alpha), Offset(x, top + height * 0.20f), Size(width, height * 0.60f))
            } else if (u in 0.30f..0.70f) {
                drawRect(pattern.cross.copy(alpha = alpha), Offset(x, top + height * 0.40f), Size(width, height * 0.20f))
            }
        }
        is FlagPattern.CantonStripes -> {
            val stripeH = height / pattern.stripeCount
            for (s in 0 until pattern.stripeCount) {
                val col = if (s % 2 == 0) pattern.stripeA else pattern.stripeB
                drawRect(col.copy(alpha = alpha), Offset(x, top + s * stripeH), Size(width, stripeH + 1f))
            }
            if (u <= pattern.cantonWidth) {
                val cH = height * pattern.cantonHeight
                drawRect(pattern.cantonColor.copy(alpha = alpha), Offset(x, top), Size(width, cH))
                // Subtle star shimmer dots inside canton
                if (((u * 40f).toInt() % 2) == 0) {
                    val dotColor = Color.White.copy(alpha = alpha * 0.85f)
                    for (row in 0 until 5) {
                        val cy = top + cH * (0.14f + row * 0.18f)
                        drawCircle(dotColor, radius = width * 0.32f, center = Offset(x + width * 0.5f, cy))
                    }
                }
            }
        }
        is FlagPattern.UnionJack -> {
            val navy = Color(0xFF012169)
            val red = Color(0xFFC8102E)
            val white = Color(0xFFFFFFFF)
            drawRect(navy.copy(alpha = alpha), Offset(x, top), Size(width, height))
            if (!pattern.isBlueEnsign) {
                // Diagonals
                val yDiag1 = top + height * u
                val yDiag2 = top + height * (1f - u)
                val bandWhite = height * 0.14f
                val bandRed = height * 0.06f
                drawRect(white.copy(alpha = alpha), Offset(x, (yDiag1 - bandWhite / 2f).coerceAtLeast(top)), Size(width, bandWhite))
                drawRect(white.copy(alpha = alpha), Offset(x, (yDiag2 - bandWhite / 2f).coerceAtLeast(top)), Size(width, bandWhite))
                drawRect(red.copy(alpha = alpha), Offset(x, (yDiag1 - bandRed / 2f).coerceAtLeast(top)), Size(width, bandRed))
                drawRect(red.copy(alpha = alpha), Offset(x, (yDiag2 - bandRed / 2f).coerceAtLeast(top)), Size(width, bandRed))
                // Central St George cross
                if (u in 0.42f..0.58f) {
                    drawRect(white.copy(alpha = alpha), Offset(x, top), Size(width, height))
                } else {
                    drawRect(white.copy(alpha = alpha), Offset(x, top + height * 0.38f), Size(width, height * 0.24f))
                }
                if (u in 0.45f..0.55f) {
                    drawRect(red.copy(alpha = alpha), Offset(x, top), Size(width, height))
                } else {
                    drawRect(red.copy(alpha = alpha), Offset(x, top + height * 0.43f), Size(width, height * 0.14f))
                }
            } else {
                // Blue ensign (AU/NZ): Union canton top-left + Southern Cross accent stars
                if (u <= 0.46f) {
                    val ch = height * 0.50f
                    if (u in 0.19f..0.27f) {
                        drawRect(white.copy(alpha = alpha), Offset(x, top), Size(width, ch))
                        drawRect(red.copy(alpha = alpha), Offset(x, top), Size(width, ch))
                    } else {
                        drawRect(white.copy(alpha = alpha), Offset(x, top + ch * 0.36f), Size(width, ch * 0.28f))
                        drawRect(red.copy(alpha = alpha), Offset(x, top + ch * 0.42f), Size(width, ch * 0.16f))
                    }
                } else if (u in 0.68f..0.74f || u in 0.80f..0.85f) {
                    drawCircle(
                        color = white.copy(alpha = alpha * 0.9f),
                        radius = width * 0.7f,
                        center = Offset(x + width * 0.5f, top + height * if (u < 0.76f) 0.38f else 0.66f),
                    )
                }
            }
        }
        is FlagPattern.CanadaLeaf -> {
            val col = if (u < 0.25f || u > 0.75f) pattern.sideRed else pattern.centerWhite
            drawRect(col.copy(alpha = alpha), Offset(x, top), Size(width, height))
            // Stylized maple leaf emblem silhouette in center
            if (u in 0.38f..0.62f) {
                val dist = abs(u - 0.50f) / 0.12f
                val leafSpan = (1f - dist * 0.72f) * height * 0.44f
                val leafTop = top + height * 0.48f - leafSpan * 0.52f
                drawRect(pattern.sideRed.copy(alpha = alpha), Offset(x, leafTop), Size(width, leafSpan))
            }
        }
        is FlagPattern.TurkeyCrescent -> {
            val white = Color.White
            drawRect(pattern.fieldRed.copy(alpha = alpha), Offset(x, top), Size(width, height))
            val aspect = 1.6f
            // Outer white disc at u = 0.37, carved by inner red disc at u = 0.415
            val dxOuter = (u - 0.37f) * aspect
            val rOuter = 0.25f
            if (abs(dxOuter) < rOuter) {
                val half = kotlin.math.sqrt((rOuter * rOuter - dxOuter * dxOuter).coerceAtLeast(0f))
                drawRect(white.copy(alpha = alpha), Offset(x, top + height * (0.5f - half)), Size(width, height * half * 2f))
            }
            val dxInner = (u - 0.415f) * aspect
            val rInner = 0.20f
            if (abs(dxInner) < rInner) {
                val half = kotlin.math.sqrt((rInner * rInner - dxInner * dxInner).coerceAtLeast(0f))
                drawRect(pattern.fieldRed.copy(alpha = alpha), Offset(x, top + height * (0.5f - half)), Size(width, height * half * 2f))
            }
            // Star accent at u ~ 0.54
            if (u in 0.51f..0.58f) {
                val d = abs(u - 0.545f) / 0.035f
                val starH = (1f - d * 0.6f) * height * 0.16f
                drawRect(white.copy(alpha = alpha), Offset(x, top + height * 0.50f - starH / 2f), Size(width, starH))
            }
        }
        is FlagPattern.UaeBars -> {
            if (u <= 0.26f) {
                drawRect(pattern.hoistRed.copy(alpha = alpha), Offset(x, top), Size(width, height))
            } else {
                val third = height / 3f
                drawRect(pattern.topGreen.copy(alpha = alpha), Offset(x, top), Size(width, third + 1f))
                drawRect(pattern.midWhite.copy(alpha = alpha), Offset(x, top + third), Size(width, third + 1f))
                drawRect(pattern.botBlack.copy(alpha = alpha), Offset(x, top + 2f * third), Size(width, third + 1f))
            }
        }
        is FlagPattern.CzechTriangle -> {
            val half = height / 2f
            drawRect(pattern.topWhite.copy(alpha = alpha), Offset(x, top), Size(width, half + 1f))
            drawRect(pattern.botRed.copy(alpha = alpha), Offset(x, top + half), Size(width, half + 1f))
            if (u <= 0.50f) {
                val frac = 1f - (u / 0.50f)
                val triTop = top + half * (1f - frac)
                val triH = height * frac
                drawRect(pattern.triangleBlue.copy(alpha = alpha), Offset(x, triTop), Size(width, triH))
            }
        }
        is FlagPattern.BrazilDiamond -> {
            drawRect(pattern.fieldGreen.copy(alpha = alpha), Offset(x, top), Size(width, height))
            val dU = abs(u - 0.50f) / 0.36f
            if (dU < 1f) {
                val span = (1f - dU) * height * 0.72f
                drawRect(pattern.diamondYellow.copy(alpha = alpha), Offset(x, top + (height - span) / 2f), Size(width, span))
            }
            val dx = (u - 0.50f) * 1.6f
            val r = 0.22f
            if (abs(dx) < r) {
                val half = kotlin.math.sqrt((r * r - dx * dx).coerceAtLeast(0f))
                drawRect(pattern.globeBlue.copy(alpha = alpha), Offset(x, top + height * (0.5f - half)), Size(width, height * half * 2f))
                drawRect(Color.White.copy(alpha = alpha * 0.85f), Offset(x, top + height * (0.48f + dx * 0.14f)), Size(width, height * 0.045f))
            }
        }
        is FlagPattern.GreeceStripes -> {
            val stripeH = height / 9f
            for (s in 0 until 9) {
                val col = if (s % 2 == 0) pattern.blue else pattern.white
                drawRect(col.copy(alpha = alpha), Offset(x, top + s * stripeH), Size(width, stripeH + 1f))
            }
            if (u <= 0.38f) {
                val ch = stripeH * 5f
                drawRect(pattern.blue.copy(alpha = alpha), Offset(x, top), Size(width, ch))
                if (u in 0.15f..0.23f) {
                    drawRect(pattern.white.copy(alpha = alpha), Offset(x, top), Size(width, ch))
                } else {
                    drawRect(pattern.white.copy(alpha = alpha), Offset(x, top + ch * 0.40f), Size(width, ch * 0.20f))
                }
            }
        }
        is FlagPattern.SouthKorea -> {
            drawRect(pattern.white.copy(alpha = alpha), Offset(x, top), Size(width, height))
            val dx = (u - 0.50f) * 1.6f
            val r = 0.24f
            if (abs(dx) < r) {
                val half = kotlin.math.sqrt((r * r - dx * dx).coerceAtLeast(0f))
                drawRect(pattern.red.copy(alpha = alpha), Offset(x, top + height * (0.5f - half)), Size(width, height * half))
                drawRect(pattern.blue.copy(alpha = alpha), Offset(x, top + height * 0.5f), Size(width, height * half))
            }
        }
    }
}

private object FlagPaletteRegistry {
    private val RED = Color(0xFFD92626)
    private val CRIMSON = Color(0xFFDC143C)
    private val DARK_RED = Color(0xFFAE1C28)
    private val WHITE = Color(0xFFF8FAFC)
    private val BLACK = Color(0xFF14181F)
    private val GOLD = Color(0xFFFFCE00)
    private val YELLOW = Color(0xFFFFD500)
    private val BLUE = Color(0xFF0057B7)
    private val ROYAL_BLUE = Color(0xFF0033A0)
    private val NAVY = Color(0xFF0A2463)
    private val SKY_BLUE = Color(0xFF74ACDF)
    private val GREEN = Color(0xFF009246)
    private val DARK_GREEN = Color(0xFF006847)
    private val SAFFRON = Color(0xFFFF9933)

    fun resolve(code: String): FlagPattern = when (code) {
        "DE" -> FlagPattern.HorizontalStripes(listOf(BLACK to 1f / 3f, RED to 1f / 3f, GOLD to 1f / 3f))
        "NL" -> FlagPattern.HorizontalStripes(listOf(DARK_RED to 1f / 3f, WHITE to 1f / 3f, Color(0xFF21468B) to 1f / 3f))
        "LU" -> FlagPattern.HorizontalStripes(listOf(RED to 1f / 3f, WHITE to 1f / 3f, Color(0xFF00A1DE) to 1f / 3f))
        "FR" -> FlagPattern.VerticalStripes(listOf(Color(0xFF002395) to 1f / 3f, WHITE to 1f / 3f, Color(0xFFED2939) to 1f / 3f))
        "IT" -> FlagPattern.VerticalStripes(listOf(GREEN to 1f / 3f, WHITE to 1f / 3f, Color(0xFFCE2B37) to 1f / 3f))
        "IE" -> FlagPattern.VerticalStripes(listOf(Color(0xFF169B62) to 1f / 3f, WHITE to 1f / 3f, Color(0xFFFF883E) to 1f / 3f))
        "BE" -> FlagPattern.VerticalStripes(listOf(BLACK to 1f / 3f, GOLD to 1f / 3f, RED to 1f / 3f))
        "RO", "MD" -> FlagPattern.VerticalStripes(listOf(Color(0xFF002B7F) to 1f / 3f, YELLOW to 1f / 3f, Color(0xFFCE1126) to 1f / 3f))
        "MX" -> FlagPattern.VerticalStripes(listOf(DARK_GREEN to 1f / 3f, WHITE to 1f / 3f, Color(0xFFCE1126) to 1f / 3f))
        "PT" -> FlagPattern.VerticalStripes(listOf(Color(0xFF006600) to 0.40f, RED to 0.60f))
        "US" -> FlagPattern.CantonStripes(Color(0xFFB22234), WHITE, 13, Color(0xFF3C3B6E))
        "GB" -> FlagPattern.UnionJack(isBlueEnsign = false)
        "AU", "NZ" -> FlagPattern.UnionJack(isBlueEnsign = true)
        "CA" -> FlagPattern.CanadaLeaf(Color(0xFFFF0000), WHITE)
        "CH" -> FlagPattern.CenterCross(Color(0xFFFF0000), WHITE)
        "SE" -> FlagPattern.NordicCross(Color(0xFF006AA7), Color(0xFFFECC00))
        "FI" -> FlagPattern.NordicCross(WHITE, Color(0xFF003580))
        "DK" -> FlagPattern.NordicCross(Color(0xFFC8102E), WHITE)
        "NO" -> FlagPattern.NordicCross(Color(0xFFBA0C2F), Color(0xFF00205B), WHITE)
        "IS" -> FlagPattern.NordicCross(Color(0xFF02529C), Color(0xFFDC1E35), WHITE)
        "JP" -> FlagPattern.CenterDisc(WHITE, Color(0xFFBC002D), 0.28f)
        "BD" -> FlagPattern.CenterDisc(Color(0xFF006A4E), Color(0xFFF42A41), 0.27f, 0.45f)
        "TR" -> FlagPattern.TurkeyCrescent(Color(0xFFE30A17))
        "AE" -> FlagPattern.UaeBars(RED, GREEN, WHITE, BLACK)
        "AT" -> FlagPattern.HorizontalStripes(listOf(Color(0xFFED2939) to 1f / 3f, WHITE to 1f / 3f, Color(0xFFED2939) to 1f / 3f))
        "PL" -> FlagPattern.HorizontalStripes(listOf(WHITE to 0.5f, CRIMSON to 0.5f))
        "ID", "SG" -> FlagPattern.HorizontalStripes(listOf(Color(0xFFEF3340) to 0.5f, WHITE to 0.5f))
        "UA" -> FlagPattern.HorizontalStripes(listOf(BLUE to 0.5f, YELLOW to 0.5f))
        "ES" -> FlagPattern.HorizontalStripes(listOf(Color(0xFFAA151B) to 0.25f, Color(0xFFF1BF00) to 0.50f, Color(0xFFAA151B) to 0.25f))
        "CZ" -> FlagPattern.CzechTriangle(WHITE, Color(0xFFD7141A), Color(0xFF11457E))
        "BG" -> FlagPattern.HorizontalStripes(listOf(WHITE to 1f / 3f, Color(0xFF00966E) to 1f / 3f, Color(0xFFD62612) to 1f / 3f))
        "HU" -> FlagPattern.HorizontalStripes(listOf(Color(0xFFCD2A3E) to 1f / 3f, WHITE to 1f / 3f, Color(0xFF436F4D) to 1f / 3f))
        "EE" -> FlagPattern.HorizontalStripes(listOf(Color(0xFF0072CE) to 1f / 3f, BLACK to 1f / 3f, WHITE to 1f / 3f))
        "LV" -> FlagPattern.HorizontalStripes(listOf(Color(0xFF9E3039) to 0.4f, WHITE to 0.2f, Color(0xFF9E3039) to 0.4f))
        "LT" -> FlagPattern.HorizontalStripes(listOf(Color(0xFFFDB913) to 1f / 3f, Color(0xFF006A44) to 1f / 3f, Color(0xFFC1272D) to 1f / 3f))
        "IN" -> FlagPattern.HorizontalStripes(listOf(SAFFRON to 1f / 3f, WHITE to 1f / 3f, Color(0xFF138808) to 1f / 3f))
        "IR" -> FlagPattern.HorizontalStripes(listOf(Color(0xFF239F40) to 1f / 3f, WHITE to 1f / 3f, Color(0xFFDA0000) to 1f / 3f))
        "RU", "SK", "SI" -> FlagPattern.HorizontalStripes(listOf(WHITE to 1f / 3f, ROYAL_BLUE to 1f / 3f, RED to 1f / 3f))
        "RS" -> FlagPattern.HorizontalStripes(listOf(Color(0xFFC6363C) to 1f / 3f, Color(0xFF0C4076) to 1f / 3f, WHITE to 1f / 3f))
        "HR" -> FlagPattern.HorizontalStripes(listOf(RED to 1f / 3f, WHITE to 1f / 3f, Color(0xFF171796) to 1f / 3f))
        "KR" -> FlagPattern.SouthKorea(WHITE, Color(0xFFCD2E3A), Color(0xFF0047A0))
        "BR" -> FlagPattern.BrazilDiamond(Color(0xFF009C3B), Color(0xFFFFDF00), Color(0xFF002776))
        "GR" -> FlagPattern.GreeceStripes(Color(0xFF0D5EAF), WHITE)
        "AR" -> FlagPattern.HorizontalStripes(listOf(SKY_BLUE to 1f / 3f, WHITE to 1f / 3f, SKY_BLUE to 1f / 3f))
        "CO" -> FlagPattern.HorizontalStripes(listOf(YELLOW to 0.5f, ROYAL_BLUE to 0.25f, RED to 0.25f))
        "TH" -> FlagPattern.HorizontalStripes(
            listOf(RED to 1f / 6f, WHITE to 1f / 6f, NAVY to 2f / 6f, WHITE to 1f / 6f, RED to 1f / 6f),
        )
        "MY" -> FlagPattern.CantonStripes(Color(0xFFCC0001), WHITE, 14, Color(0xFF010066))
        "AM" -> FlagPattern.HorizontalStripes(listOf(RED to 1f / 3f, ROYAL_BLUE to 1f / 3f, SAFFRON to 1f / 3f))
        "AZ" -> FlagPattern.HorizontalStripes(listOf(Color(0xFF00B5E2) to 1f / 3f, Color(0xFFEF3340) to 1f / 3f, Color(0xFF509E2F) to 1f / 3f))
        "GE" -> FlagPattern.CenterCross(WHITE, Color(0xFFFF0000))
        "HK", "TW", "VN" -> FlagPattern.CenterDisc(Color(0xFFDE2910), YELLOW, 0.20f)
        "IL" -> FlagPattern.HorizontalStripes(listOf(WHITE to 0.16f, BLUE to 0.14f, WHITE to 0.40f, BLUE to 0.14f, WHITE to 0.16f))
        "EG" -> FlagPattern.HorizontalStripes(listOf(Color(0xFFCE1126) to 1f / 3f, WHITE to 1f / 3f, BLACK to 1f / 3f))
        "SA", "PK" -> FlagPattern.VerticalStripes(listOf(WHITE to 0.22f, Color(0xFF006C35) to 0.78f))
        "QA" -> FlagPattern.VerticalStripes(listOf(WHITE to 0.30f, Color(0xFF8A1538) to 0.70f))
        "ZA" -> FlagPattern.HorizontalStripes(listOf(RED to 0.34f, Color(0xFF007749) to 0.32f, ROYAL_BLUE to 0.34f))
        "CL" -> FlagPattern.CantonStripes(WHITE, RED, 2, ROYAL_BLUE, 0.36f, 0.50f)
        "KZ" -> FlagPattern.CenterDisc(Color(0xFF00AFCA), Color(0xFFFEC50C), 0.22f)
        else -> {
            // Deterministic dignified tricolor palette for any other ISO code
            val h1 = ((code[0].code * 31 + code[1].code * 17) % 360).toFloat()
            val c1 = Color.hsv(h1, 0.65f, 0.72f)
            val c2 = Color.hsv((h1 + 140f) % 360f, 0.55f, 0.68f)
            FlagPattern.HorizontalStripes(listOf(c1 to 1f / 3f, WHITE to 1f / 3f, c2 to 1f / 3f))
        }
    }
}
