package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.LruCache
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
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * High-definition, matte waving country flag background rendered full-bleed behind the transparent
 * header and Tunnel Dashboard.
 *
 * Renders each country flag ONCE onto an anti-aliased 960x640 offscreen Bitmap and warps it smoothly
 * across contiguous non-overlapping columns inside a single uniform-opacity composited layer (so zero
 * vertical pinstripe artifacts ever appear), finished with a calm matte theme scrim.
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
        enter = fadeIn(animationSpec = tween(durationMillis = 650)),
        exit = fadeOut(animationSpec = tween(durationMillis = 400)),
        modifier = modifier,
    ) {
        val cs = MaterialTheme.colorScheme
        val isDark = cs.background.luminance() < 0.5f
        val flagBitmap = remember(cleanCode) { HighResFlagRenderer.getOrRender(cleanCode) }

        val infinite = rememberInfiniteTransition(label = "hd_waving_flag")
        val phase by infinite.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 5200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "hd_flag_phase",
        )

        val flagLayerAlpha = if (isDark) 0.28f else 0.20f

        Box(modifier = Modifier.fillMaxSize()) {
            // Layer 1: Smooth cloth wave composited at a single uniform opacity (no strip overlap seams!)
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = flagLayerAlpha },
            ) {
                val w = size.width
                val h = size.height
                if (w <= 0f || h <= 0f) return@Canvas

                val srcW = flagBitmap.width
                val srcH = flagBitmap.height
                val flagTop = -h * 0.02f
                val flagHeight = h * 0.62f
                val strips = 96
                val primaryAmp = flagHeight * 0.026f
                val secondaryAmp = flagHeight * 0.009f

                for (i in 0 until strips) {
                    val u0 = i.toFloat() / strips.toFloat()
                    val u1 = (i + 1).toFloat() / strips.toFloat()
                    val uMid = (u0 + u1) * 0.5f

                    val flutter = 0.20f + 0.80f * uMid
                    val a1 = (uMid * 2.05f * PI.toFloat()) - phase
                    val a2 = (uMid * 4.10f * PI.toFloat()) - (phase * 1.40f)
                    val dy = (sin(a1) * primaryAmp + sin(a2) * secondaryAmp) * flutter
                    val slope = (cos(a1) * 0.72f + cos(a2) * 0.28f) * flutter

                    val sX = (u0 * srcW).roundToInt().coerceIn(0, srcW - 1)
                    val sNextX = (u1 * srcW).roundToInt().coerceIn(sX + 1, srcW)
                    val sW = (sNextX - sX).coerceAtLeast(1)

                    val dX = (u0 * w).roundToInt()
                    val dNextX = (u1 * w).roundToInt()
                    val dW = (dNextX - dX).coerceAtLeast(1)
                    val dY = (flagTop + dy).roundToInt()
                    val dH = flagHeight.roundToInt()

                    drawImage(
                        image = flagBitmap,
                        srcOffset = IntOffset(sX, 0),
                        srcSize = IntSize(sW, srcH),
                        dstOffset = IntOffset(dX, dY),
                        dstSize = IntSize(dW, dH),
                        alpha = 1f,
                        filterQuality = FilterQuality.High,
                    )

                    // Subtle cloth fold shading matching exact column bounds
                    if (slope > 0f) {
                        val hiAlpha = (slope * 0.14f).coerceIn(0f, 0.16f)
                        drawRect(
                            color = Color.White.copy(alpha = hiAlpha),
                            topLeft = Offset(dX.toFloat(), dY.toFloat()),
                            size = Size(dW.toFloat(), dH.toFloat()),
                        )
                    } else {
                        val shAlpha = (-slope * 0.20f).coerceIn(0f, 0.24f)
                        drawRect(
                            color = Color.Black.copy(alpha = shAlpha),
                            topLeft = Offset(dX.toFloat(), dY.toFloat()),
                            size = Size(dW.toFloat(), dH.toFloat()),
                        )
                    }
                }
            }

            // Layer 2: Calm matte scrim ensuring crisp legibility behind transparent header & content
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.00f to cs.background.copy(alpha = if (isDark) 0.34f else 0.36f),
                        0.16f to cs.background.copy(alpha = if (isDark) 0.18f else 0.22f),
                        0.40f to cs.background.copy(alpha = if (isDark) 0.42f else 0.48f),
                        0.58f to cs.background.copy(alpha = 0.92f),
                        0.68f to cs.background,
                        1.00f to cs.background,
                    ),
                    topLeft = Offset.Zero,
                    size = size,
                )

                drawRect(
                    brush = Brush.horizontalGradient(
                        0.00f to cs.background.copy(alpha = 0.28f),
                        0.14f to Color.Transparent,
                        0.86f to Color.Transparent,
                        1.00f to cs.background.copy(alpha = 0.28f),
                    ),
                    topLeft = Offset.Zero,
                    size = size,
                )
            }
        }
    }
}

internal object HighResFlagRenderer {
    private const val WIDTH = 960
    private const val HEIGHT = 640

    private val cache = LruCache<String, ImageBitmap>(8)

    fun getOrRender(code: String): ImageBitmap {
        cache.get(code)?.let { return it }
        val bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val c = AndroidCanvas(bmp)
        drawCountryFlag(c, code, WIDTH.toFloat(), HEIGHT.toFloat())
        return bmp.asImageBitmap().also { cache.put(code, it) }
    }

    /**
     * Renders a crisp full-color rounded country flag bitmap for the notification drawer large icon.
     */
    fun renderNotificationLargeFlag(code: String, size: Int = 128): Bitmap {
        val clean = code.trim().uppercase(Locale.US)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(out)
        val flagW = (size * 0.88f).roundToInt()
        val flagH = (flagW * 0.68f).roundToInt()
        val left = (size - flagW) / 2f
        val top = (size - flagH) / 2f
        val corner = size * 0.10f

        val rawFlag = Bitmap.createBitmap(flagW, flagH, Bitmap.Config.ARGB_8888)
        drawCountryFlag(AndroidCanvas(rawFlag), clean, flagW.toFloat(), flagH.toFloat())

        val clipPath = Path().apply {
            addRoundRect(RectF(left, top, left + flagW, top + flagH), corner, corner, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawBitmap(rawFlag, left, top, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        canvas.restore()
        rawFlag.recycle()

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x44000000
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        canvas.drawRoundRect(RectF(left, top, left + flagW, top + flagH), corner, corner, borderPaint)
        return out
    }

    /**
     * Renders the actual country flag for the Android status bar (`setSmallIcon`).
     * Preserves true RGB colors (for color status bars such as MIUI/HyperOS) while encoding
     * high-contrast luminance into the alpha channel + crisp flag border so monochrome Android
     * status bars (Pixel/Samsung/AOSP) render the actual flag pattern (Union Jack, stripes,
     * stars, crosses) instead of a solid white box or text code like "GB".
     */
    fun renderStatusBarFlagBitmap(code: String, size: Int = 72): Bitmap {
        val clean = code.trim().uppercase(Locale.US)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(out)
        val flagW = (size * 0.86f).roundToInt()
        val flagH = (flagW * 0.68f).roundToInt()
        val left = (size - flagW) / 2f
        val top = (size - flagH) / 2f
        val corner = size * 0.09f

        val rawFlag = Bitmap.createBitmap(flagW, flagH, Bitmap.Config.ARGB_8888)
        drawCountryFlag(AndroidCanvas(rawFlag), clean, flagW.toFloat(), flagH.toFloat())

        // Dual-mode pixel pass: keep real RGB colors AND map perceptual luminance to crisp alpha bands
        // so monochrome status bars display distinct light/mid/dark flag bands & symbols cleanly.
        val pixels = IntArray(flagW * flagH)
        rawFlag.getPixels(pixels, 0, flagW, 0, 0, flagW, flagH)
        for (i in pixels.indices) {
            val px = pixels[i]
            val srcA = (px ushr 24) and 0xFF
            if (srcA == 0) continue
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            val mappedAlpha = when {
                lum >= 0.78f -> 255
                lum >= 0.45f -> 185
                lum >= 0.24f -> 125
                else -> 58
            }
            val finalA = ((mappedAlpha * srcA) / 255).coerceIn(0, 255)
            pixels[i] = (finalA shl 24) or (r shl 16) or (g shl 8) or b
        }
        rawFlag.setPixels(pixels, 0, flagW, 0, 0, flagW, flagH)

        val clipPath = Path().apply {
            addRoundRect(RectF(left, top, left + flagW, top + flagH), corner, corner, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawBitmap(rawFlag, left, top, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        canvas.restore()
        rawFlag.recycle()

        // Crisp flag border ensures even dark-edged flags (e.g. DE black top stripe) hold a clean flag frame
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.6f
        }
        canvas.drawRoundRect(
            RectF(left + 1f, top + 1f, left + flagW - 1f, top + flagH - 1f),
            corner,
            corner,
            borderPaint,
        )
        return out
    }

    private fun paint(colorInt: Int, style: Paint.Style = Paint.Style.FILL, strokeW: Float = 0f): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            color = colorInt
            this.style = style
            strokeWidth = strokeW
        }

    private fun fillRect(c: AndroidCanvas, l: Float, t: Float, r: Float, b: Float, colorInt: Int) {
        c.drawRect(l, t, r, b, paint(colorInt))
    }

    private fun drawHStripes(c: AndroidCanvas, w: Float, h: Float, stripes: List<Pair<Int, Float>>) {
        var y = 0f
        for ((col, frac) in stripes) {
            val sh = h * frac
            fillRect(c, 0f, y, w, (y + sh + 1f).coerceAtMost(h), col)
            y += sh
        }
    }

    private fun drawVStripes(c: AndroidCanvas, w: Float, h: Float, stripes: List<Pair<Int, Float>>) {
        var x = 0f
        for ((col, frac) in stripes) {
            val sw = w * frac
            fillRect(c, x, 0f, (x + sw + 1f).coerceAtMost(w), h, col)
            x += sw
        }
    }

    private fun drawNordicCross(c: AndroidCanvas, w: Float, h: Float, field: Int, cross: Int, fimb: Int? = null) {
        fillRect(c, 0f, 0f, w, h, field)
        if (fimb != null) {
            fillRect(c, w * 0.25f, 0f, w * 0.43f, h, fimb)
            fillRect(c, 0f, h * 0.36f, w, h * 0.64f, fimb)
        }
        fillRect(c, w * 0.285f, 0f, w * 0.395f, h, cross)
        fillRect(c, 0f, h * 0.41f, w, h * 0.59f, cross)
    }

    private fun drawStar(
        c: AndroidCanvas,
        cx: Float,
        cy: Float,
        outerR: Float,
        innerR: Float,
        points: Int,
        colorInt: Int,
        rotationDeg: Float = -90f,
    ) {
        val path = Path()
        val step = PI / points
        val startRad = Math.toRadians(rotationDeg.toDouble())
        for (i in 0 until points * 2) {
            val r = if (i % 2 == 0) outerR else innerR
            val a = startRad + i * step
            val px = cx + (r * cos(a)).toFloat()
            val py = cy + (r * sin(a)).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        c.drawPath(path, paint(colorInt))
    }

    private fun drawUnionJack(c: AndroidCanvas, x0: Float, y0: Float, w: Float, h: Float) {
        c.save()
        c.clipRect(x0, y0, x0 + w, y0 + h)
        c.translate(x0, y0)
        val navy = 0xFF012169.toInt()
        val white = 0xFFFFFFFF.toInt()
        val red = 0xFFC8102E.toInt()

        fillRect(c, 0f, 0f, w, h, navy)
        val whiteDiag = paint(white, Paint.Style.STROKE, h * 0.20f)
        val redDiag = paint(red, Paint.Style.STROKE, h * 0.08f)
        c.drawLine(0f, 0f, w, h, whiteDiag)
        c.drawLine(w, 0f, 0f, h, whiteDiag)
        c.drawLine(0f, 0f, w, h, redDiag)
        c.drawLine(w, 0f, 0f, h, redDiag)

        // Central St George white fimbriation + red cross
        fillRect(c, w * 0.40f, 0f, w * 0.60f, h, white)
        fillRect(c, 0f, h * 0.34f, w, h * 0.66f, white)
        fillRect(c, w * 0.44f, 0f, w * 0.56f, h, red)
        fillRect(c, 0f, h * 0.40f, w, h * 0.60f, red)
        c.restore()
    }

    private fun drawCountryFlag(c: AndroidCanvas, code: String, w: Float, h: Float) {
        val white = 0xFFF8FAFC.toInt()
        val black = 0xFF12161E.toInt()
        val red = 0xFFD92323.toInt()
        val darkRed = 0xFFAE1C28.toInt()
        val crimson = 0xFFDC143C.toInt()
        val gold = 0xFFFFCE00.toInt()
        val yellow = 0xFFFFD500.toInt()
        val blue = 0xFF0057B7.toInt()
        val royalBlue = 0xFF0033A0.toInt()
        val navy = 0xFF012169.toInt()
        val skyBlue = 0xFF74ACDF.toInt()
        val green = 0xFF009246.toInt()
        val darkGreen = 0xFF006847.toInt()
        val saffron = 0xFFFF9933.toInt()

        when (code) {
            "US" -> {
                val usRed = 0xFFB22234.toInt()
                val usBlue = 0xFF3C3B6E.toInt()
                val sh = h / 13f
                for (i in 0 until 13) {
                    fillRect(c, 0f, i * sh, w, (i + 1) * sh + 1f, if (i % 2 == 0) usRed else white)
                }
                val cw = w * 0.40f
                val ch = sh * 7f
                fillRect(c, 0f, 0f, cw, ch, usBlue)
                // 50 stars (9 alternating rows: 6 and 5 stars)
                val starR = sh * 0.34f
                for (row in 0 until 9) {
                    val cols = if (row % 2 == 0) 6 else 5
                    val y = ch * (row + 1) / 10f
                    for (col in 0 until cols) {
                        val x = if (cols == 6) {
                            cw * (col * 2 + 1) / 12f
                        } else {
                            cw * (col * 2 + 2) / 12f
                        }
                        drawStar(c, x, y, starR, starR * 0.4f, 5, white)
                    }
                }
            }
            "GB" -> drawUnionJack(c, 0f, 0f, w, h)
            "AU", "NZ" -> {
                fillRect(c, 0f, 0f, w, h, navy)
                drawUnionJack(c, 0f, 0f, w * 0.50f, h * 0.50f)
                val starCol = if (code == "NZ") 0xFFCC142B.toInt() else white
                val borderCol = white
                if (code == "AU") {
                    drawStar(c, w * 0.25f, h * 0.75f, h * 0.13f, h * 0.055f, 7, white)
                }
                val southernCross = listOf(
                    Triple(0.75f, 0.20f, 0.06f),
                    Triple(0.64f, 0.44f, 0.055f),
                    Triple(0.86f, 0.40f, 0.055f),
                    Triple(0.75f, 0.80f, 0.065f),
                )
                for ((rx, ry, rr) in southernCross) {
                    val pts = if (code == "AU") 7 else 5
                    if (code == "NZ") {
                        drawStar(c, w * rx, h * ry, h * rr * 1.25f, h * rr * 0.52f, pts, borderCol)
                    }
                    drawStar(c, w * rx, h * ry, h * rr, h * rr * 0.42f, pts, starCol)
                }
            }
            "BR" -> {
                fillRect(c, 0f, 0f, w, h, 0xFF009C3B.toInt())
                val diamond = Path().apply {
                    moveTo(w * 0.50f, h * 0.10f)
                    lineTo(w * 0.88f, h * 0.50f)
                    lineTo(w * 0.50f, h * 0.90f)
                    lineTo(w * 0.12f, h * 0.50f)
                    close()
                }
                c.drawPath(diamond, paint(0xFFFFDF00.toInt()))
                val globeR = h * 0.265f
                val cx = w * 0.50f
                val cy = h * 0.50f
                c.drawCircle(cx, cy, globeR, paint(0xFF002776.toInt()))
                // Curved white equatorial banner clipped inside globe
                c.save()
                val clipPath = Path().apply { addCircle(cx, cy, globeR, Path.Direction.CW) }
                c.clipPath(clipPath)
                val bandPaint = paint(white, Paint.Style.STROKE, globeR * 0.20f)
                val arcRect = RectF(cx - globeR * 1.45f, cy - globeR * 0.12f, cx + globeR * 1.15f, cy + globeR * 2.20f)
                c.drawArc(arcRect, 200f, 120f, false, bandPaint)
                // Southern sky stars
                val starOffsets = listOf(
                    -0.45f to 0.22f, -0.25f to 0.36f, 0.0f to 0.28f,
                    0.22f to 0.42f, 0.42f to 0.24f, 0.12f to -0.35f,
                    -0.14f to 0.52f, 0.08f to 0.62f,
                )
                for ((ox, oy) in starOffsets) {
                    drawStar(c, cx + globeR * ox, cy + globeR * oy, globeR * 0.075f, globeR * 0.032f, 5, white)
                }
                c.restore()
            }
            "CA" -> {
                val caRed = 0xFFD80621.toInt()
                drawVStripes(c, w, h, listOf(caRed to 0.25f, white to 0.50f, caRed to 0.25f))
                // Crisp 11-point Canadian Maple Leaf vector silhouette
                val cx = w * 0.50f
                val cy = h * 0.52f
                val s = h * 0.34f
                val leaf = Path().apply {
                    moveTo(cx, cy - s * 0.95f)
                    lineTo(cx + s * 0.16f, cy - s * 0.62f)
                    lineTo(cx + s * 0.36f, cy - s * 0.72f)
                    lineTo(cx + s * 0.28f, cy - s * 0.25f)
                    lineTo(cx + s * 0.62f, cy - s * 0.48f)
                    lineTo(cx + s * 0.56f, cy - s * 0.26f)
                    lineTo(cx + s * 0.88f, cy - s * 0.20f)
                    lineTo(cx + s * 0.66f, cy + s * 0.04f)
                    lineTo(cx + s * 0.76f, cy + s * 0.18f)
                    lineTo(cx + s * 0.42f, cy + s * 0.28f)
                    lineTo(cx + s * 0.46f, cy + s * 0.42f)
                    lineTo(cx + s * 0.06f, cy + s * 0.36f)
                    lineTo(cx + s * 0.05f, cy + s * 0.88f)
                    lineTo(cx - s * 0.05f, cy + s * 0.88f)
                    lineTo(cx - s * 0.06f, cy + s * 0.36f)
                    lineTo(cx - s * 0.46f, cy + s * 0.42f)
                    lineTo(cx - s * 0.42f, cy + s * 0.28f)
                    lineTo(cx - s * 0.76f, cy + s * 0.18f)
                    lineTo(cx - s * 0.66f, cy + s * 0.04f)
                    lineTo(cx - s * 0.88f, cy - s * 0.20f)
                    lineTo(cx - s * 0.56f, cy - s * 0.26f)
                    lineTo(cx - s * 0.62f, cy - s * 0.48f)
                    lineTo(cx - s * 0.28f, cy - s * 0.25f)
                    lineTo(cx - s * 0.36f, cy - s * 0.72f)
                    lineTo(cx - s * 0.16f, cy - s * 0.62f)
                    close()
                }
                c.drawPath(leaf, paint(caRed))
            }
            "KR" -> {
                fillRect(c, 0f, 0f, w, h, white)
                val cx = w * 0.50f
                val cy = h * 0.50f
                val r = h * 0.24f
                val krRed = 0xFFCD2E3A.toInt()
                val krBlue = 0xFF0047A0.toInt()
                val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                c.drawArc(oval, 180f, 180f, true, paint(krRed))
                c.drawArc(oval, 0f, 180f, true, paint(krBlue))
                c.drawCircle(cx - r / 2f, cy, r / 2f, paint(krRed))
                c.drawCircle(cx + r / 2f, cy, r / 2f, paint(krBlue))

                // 4 Corner Trigrams (Geon, Gon, Gam, Ri)
                val barW = r * 0.92f
                val barH = r * 0.13f
                val barGap = r * 0.20f
                fun drawTrigram(angleDeg: Float, broken: BooleanArray) {
                    c.save()
                    c.translate(cx, cy)
                    c.rotate(angleDeg)
                    val dist = r * 1.48f
                    for (idx in 0 until 3) {
                        val y = -(dist + idx * barGap)
                        if (!broken[idx]) {
                            fillRect(c, -barW / 2f, y - barH / 2f, barW / 2f, y + barH / 2f, black)
                        } else {
                            val gap = barW * 0.08f
                            fillRect(c, -barW / 2f, y - barH / 2f, -gap / 2f, y + barH / 2f, black)
                            fillRect(c, gap / 2f, y - barH / 2f, barW / 2f, y + barH / 2f, black)
                        }
                    }
                    c.restore()
                }
                drawTrigram(-56f, booleanArrayOf(false, false, false))
                drawTrigram(56f, booleanArrayOf(true, false, true))
                drawTrigram(124f, booleanArrayOf(true, true, true))
                drawTrigram(-124f, booleanArrayOf(false, true, false))
            }
            "TR" -> {
                val trRed = 0xFFE30A17.toInt()
                fillRect(c, 0f, 0f, w, h, trRed)
                c.drawCircle(w * 0.36f, h * 0.50f, h * 0.25f, paint(white))
                c.drawCircle(w * 0.405f, h * 0.50f, h * 0.20f, paint(trRed))
                drawStar(c, w * 0.57f, h * 0.50f, h * 0.12f, h * 0.048f, 5, white, rotationDeg = -18f)
            }
            "IR" -> {
                val irGreen = 0xFF239F40.toInt()
                val irRed = 0xFFDA0000.toInt()
                drawHStripes(c, w, h, listOf(irGreen to 1f / 3f, white to 1f / 3f, irRed to 1f / 3f))
                // Subtle Kufic trim lines along green/white and white/red borders
                val trimPaint = paint(white, Paint.Style.STROKE, h * 0.012f)
                c.drawLine(0f, h * 0.315f, w, h * 0.315f, trimPaint)
                c.drawLine(0f, h * 0.685f, w, h * 0.685f, trimPaint)
                // Stylized central red emblem
                val cx = w * 0.50f
                val cy = h * 0.50f
                val r = h * 0.115f
                val stroke = paint(irRed, Paint.Style.STROKE, r * 0.17f)
                c.drawArc(RectF(cx - r, cy - r * 0.9f, cx + r, cy + r * 0.9f), -65f, 130f, false, stroke)
                c.drawArc(RectF(cx - r, cy - r * 0.9f, cx + r, cy + r * 0.9f), 115f, 130f, false, stroke)
                c.drawArc(RectF(cx - r * 0.58f, cy - r * 0.85f, cx + r * 0.58f, cy + r * 0.85f), -55f, 110f, false, stroke)
                c.drawArc(RectF(cx - r * 0.58f, cy - r * 0.85f, cx + r * 0.58f, cy + r * 0.85f), 125f, 110f, false, stroke)
                c.drawLine(cx, cy - r * 0.95f, cx, cy + r * 0.95f, stroke)
            }
            "IN" -> {
                drawHStripes(c, w, h, listOf(saffron to 1f / 3f, white to 1f / 3f, 0xFF138808.toInt() to 1f / 3f))
                val cx = w * 0.50f
                val cy = h * 0.50f
                val r = h * 0.135f
                val chakraBlue = 0xFF000080.toInt()
                c.drawCircle(cx, cy, r, paint(chakraBlue, Paint.Style.STROKE, h * 0.014f))
                c.drawCircle(cx, cy, r * 0.16f, paint(chakraBlue))
                val spokePaint = paint(chakraBlue, Paint.Style.STROKE, h * 0.006f)
                for (i in 0 until 24) {
                    val a = i * (2.0 * PI / 24.0)
                    c.drawLine(cx, cy, cx + (r * cos(a)).toFloat(), cy + (r * sin(a)).toFloat(), spokePaint)
                }
            }
            "DE" -> drawHStripes(c, w, h, listOf(black to 1f / 3f, red to 1f / 3f, gold to 1f / 3f))
            "NL" -> drawHStripes(c, w, h, listOf(darkRed to 1f / 3f, white to 1f / 3f, 0xFF21468B.toInt() to 1f / 3f))
            "LU" -> drawHStripes(c, w, h, listOf(red to 1f / 3f, white to 1f / 3f, 0xFF00A1DE.toInt() to 1f / 3f))
            "FR" -> drawVStripes(c, w, h, listOf(0xFF002395.toInt() to 1f / 3f, white to 1f / 3f, 0xFFED2939.toInt() to 1f / 3f))
            "IT" -> drawVStripes(c, w, h, listOf(green to 1f / 3f, white to 1f / 3f, 0xFFCE2B37.toInt() to 1f / 3f))
            "IE" -> drawVStripes(c, w, h, listOf(0xFF169B62.toInt() to 1f / 3f, white to 1f / 3f, 0xFFFF883E.toInt() to 1f / 3f))
            "BE" -> drawVStripes(c, w, h, listOf(black to 1f / 3f, gold to 1f / 3f, red to 1f / 3f))
            "RO", "MD" -> drawVStripes(c, w, h, listOf(0xFF002B7F.toInt() to 1f / 3f, yellow to 1f / 3f, 0xFFCE1126.toInt() to 1f / 3f))
            "MX" -> {
                drawVStripes(c, w, h, listOf(darkGreen to 1f / 3f, white to 1f / 3f, 0xFFCE1126.toInt() to 1f / 3f))
                c.drawCircle(w * 0.50f, h * 0.50f, h * 0.11f, paint(0xFF8B5A2B.toInt()))
                c.drawCircle(w * 0.50f, h * 0.50f, h * 0.06f, paint(darkGreen))
            }
            "PT" -> {
                drawVStripes(c, w, h, listOf(0xFF006600.toInt() to 0.40f, red to 0.60f))
                c.drawCircle(w * 0.40f, h * 0.50f, h * 0.17f, paint(yellow))
                c.drawCircle(w * 0.40f, h * 0.50f, h * 0.11f, paint(red))
                c.drawCircle(w * 0.40f, h * 0.50f, h * 0.065f, paint(white))
            }
            "CH" -> {
                fillRect(c, 0f, 0f, w, h, 0xFFFF0000.toInt())
                fillRect(c, w * 0.43f, h * 0.18f, w * 0.57f, h * 0.82f, white)
                fillRect(c, w * 0.29f, h * 0.39f, w * 0.71f, h * 0.61f, white)
            }
            "SE" -> drawNordicCross(c, w, h, 0xFF006AA7.toInt(), 0xFFFECC00.toInt())
            "FI" -> drawNordicCross(c, w, h, white, 0xFF003580.toInt())
            "DK" -> drawNordicCross(c, w, h, 0xFFC8102E.toInt(), white)
            "NO" -> drawNordicCross(c, w, h, 0xFFBA0C2F.toInt(), 0xFF00205B.toInt(), white)
            "IS" -> drawNordicCross(c, w, h, 0xFF02529C.toInt(), 0xFFDC1E35.toInt(), white)
            "JP" -> {
                fillRect(c, 0f, 0f, w, h, white)
                c.drawCircle(w * 0.50f, h * 0.50f, h * 0.29f, paint(0xFFBC002D.toInt()))
            }
            "BD" -> {
                fillRect(c, 0f, 0f, w, h, 0xFF006A4E.toInt())
                c.drawCircle(w * 0.45f, h * 0.50f, h * 0.28f, paint(0xFFF42A41.toInt()))
            }
            "SG" -> {
                val sgRed = 0xFFEF3340.toInt()
                drawHStripes(c, w, h, listOf(sgRed to 0.5f, white to 0.5f))
                c.drawCircle(w * 0.22f, h * 0.25f, h * 0.16f, paint(white))
                c.drawCircle(w * 0.255f, h * 0.25f, h * 0.14f, paint(sgRed))
                val cx = w * 0.31f
                val cy = h * 0.25f
                val ringR = h * 0.085f
                for (i in 0 until 5) {
                    val a = Math.toRadians(-90.0 + i * 72.0)
                    drawStar(c, cx + (ringR * cos(a)).toFloat(), cy + (ringR * sin(a)).toFloat(), h * 0.032f, h * 0.013f, 5, white)
                }
            }
            "ID" -> drawHStripes(c, w, h, listOf(0xFFCE1126.toInt() to 0.5f, white to 0.5f))
            "PL" -> drawHStripes(c, w, h, listOf(white to 0.5f, crimson to 0.5f))
            "UA" -> drawHStripes(c, w, h, listOf(blue to 0.5f, yellow to 0.5f))
            "AT" -> drawHStripes(c, w, h, listOf(0xFFED2939.toInt() to 1f / 3f, white to 1f / 3f, 0xFFED2939.toInt() to 1f / 3f))
            "ES" -> {
                drawHStripes(c, w, h, listOf(0xFFAA151B.toInt() to 0.25f, 0xFFF1BF00.toInt() to 0.50f, 0xFFAA151B.toInt() to 0.25f))
                fillRect(c, w * 0.22f, h * 0.36f, w * 0.34f, h * 0.64f, 0xFFAA151B.toInt())
                c.drawCircle(w * 0.28f, h * 0.50f, h * 0.06f, paint(0xFFF1BF00.toInt()))
            }
            "CZ" -> {
                drawHStripes(c, w, h, listOf(white to 0.5f, 0xFFD7141A.toInt() to 0.5f))
                val tri = Path().apply {
                    moveTo(0f, 0f)
                    lineTo(w * 0.50f, h * 0.50f)
                    lineTo(0f, h)
                    close()
                }
                c.drawPath(tri, paint(0xFF11457E.toInt()))
            }
            "AE" -> {
                fillRect(c, 0f, 0f, w * 0.26f, h, 0xFFFF0000.toInt())
                fillRect(c, w * 0.26f, 0f, w, h / 3f, green)
                fillRect(c, w * 0.26f, h / 3f, w, 2f * h / 3f, white)
                fillRect(c, w * 0.26f, 2f * h / 3f, w, h, black)
            }
            "GR" -> {
                val grBlue = 0xFF0D5EAF.toInt()
                val sh = h / 9f
                for (i in 0 until 9) {
                    fillRect(c, 0f, i * sh, w, (i + 1) * sh + 1f, if (i % 2 == 0) grBlue else white)
                }
                val cs = sh * 5f
                fillRect(c, 0f, 0f, cs, cs, grBlue)
                fillRect(c, cs * 0.40f, 0f, cs * 0.60f, cs, white)
                fillRect(c, 0f, cs * 0.40f, cs, cs * 0.60f, white)
            }
            "VN" -> {
                fillRect(c, 0f, 0f, w, h, 0xFFDA251D.toInt())
                drawStar(c, w * 0.50f, h * 0.50f, h * 0.28f, h * 0.11f, 5, yellow)
            }
            "CN" -> {
                fillRect(c, 0f, 0f, w, h, 0xFFDE2910.toInt())
                drawStar(c, w * 0.17f, h * 0.25f, h * 0.14f, h * 0.055f, 5, yellow)
                val small = listOf(0.32f to 0.11f, 0.37f to 0.20f, 0.37f to 0.32f, 0.32f to 0.42f)
                for ((sx, sy) in small) {
                    drawStar(c, w * sx, h * sy, h * 0.045f, h * 0.018f, 5, yellow)
                }
            }
            "HK" -> {
                fillRect(c, 0f, 0f, w, h, 0xFFDE2910.toInt())
                val cx = w * 0.50f
                val cy = h * 0.50f
                for (i in 0 until 5) {
                    val a = Math.toRadians(-90.0 + i * 72.0)
                    c.drawCircle(cx + (h * 0.13f * cos(a)).toFloat(), cy + (h * 0.13f * sin(a)).toFloat(), h * 0.085f, paint(white))
                }
            }
            "TW" -> {
                fillRect(c, 0f, 0f, w, h, 0xFFFE0000.toInt())
                fillRect(c, 0f, 0f, w * 0.50f, h * 0.50f, 0xFF000095.toInt())
                drawStar(c, w * 0.25f, h * 0.25f, h * 0.15f, h * 0.08f, 12, white)
                c.drawCircle(w * 0.25f, h * 0.25f, h * 0.072f, paint(0xFF000095.toInt()))
                c.drawCircle(w * 0.25f, h * 0.25f, h * 0.062f, paint(white))
            }
            "CL" -> {
                drawHStripes(c, w, h, listOf(white to 0.5f, 0xFFD52B1E.toInt() to 0.5f))
                fillRect(c, 0f, 0f, w * 0.34f, h * 0.50f, 0xFF0039A6.toInt())
                drawStar(c, w * 0.17f, h * 0.25f, h * 0.14f, h * 0.056f, 5, white)
            }
            "AR" -> {
                drawHStripes(c, w, h, listOf(skyBlue to 1f / 3f, white to 1f / 3f, skyBlue to 1f / 3f))
                drawStar(c, w * 0.50f, h * 0.50f, h * 0.115f, h * 0.07f, 16, 0xFFF6B40E.toInt())
                c.drawCircle(w * 0.50f, h * 0.50f, h * 0.06f, paint(0xFFF6B40E.toInt()))
            }
            "ZA" -> {
                fillRect(c, 0f, 0f, w, h * 0.34f, 0xFFE03C31.toInt())
                fillRect(c, 0f, h * 0.66f, w, h, 0xFF001489.toInt())
                fillRect(c, 0f, h * 0.34f, w, h * 0.66f, white)
                val yPath = Path().apply {
                    moveTo(0f, 0f)
                    lineTo(w * 0.44f, h * 0.50f)
                    lineTo(0f, h)
                    lineTo(0f, h * 0.80f)
                    lineTo(w * 0.28f, h * 0.50f)
                    lineTo(0f, h * 0.20f)
                    close()
                }
                c.drawPath(yPath, paint(0xFF007749.toInt()))
                fillRect(c, w * 0.36f, h * 0.40f, w, h * 0.60f, 0xFF007749.toInt())
                val blackTri = Path().apply {
                    moveTo(0f, h * 0.16f)
                    lineTo(w * 0.28f, h * 0.50f)
                    lineTo(0f, h * 0.84f)
                    close()
                }
                c.drawPath(blackTri, paint(black))
            }
            "BG" -> drawHStripes(c, w, h, listOf(white to 1f / 3f, 0xFF00966E.toInt() to 1f / 3f, 0xFFD62612.toInt() to 1f / 3f))
            "HU" -> drawHStripes(c, w, h, listOf(0xFFCD2A3E.toInt() to 1f / 3f, white to 1f / 3f, 0xFF436F4D.toInt() to 1f / 3f))
            "EE" -> drawHStripes(c, w, h, listOf(0xFF0072CE.toInt() to 1f / 3f, black to 1f / 3f, white to 1f / 3f))
            "LV" -> drawHStripes(c, w, h, listOf(0xFF9E3039.toInt() to 0.4f, white to 0.2f, 0xFF9E3039.toInt() to 0.4f))
            "LT" -> drawHStripes(c, w, h, listOf(0xFFFDB913.toInt() to 1f / 3f, 0xFF006A44.toInt() to 1f / 3f, 0xFFC1272D.toInt() to 1f / 3f))
            "RU", "SK", "SI" -> drawHStripes(c, w, h, listOf(white to 1f / 3f, royalBlue to 1f / 3f, red to 1f / 3f))
            "RS" -> drawHStripes(c, w, h, listOf(0xFFC6363C.toInt() to 1f / 3f, 0xFF0C4076.toInt() to 1f / 3f, white to 1f / 3f))
            "HR" -> drawHStripes(c, w, h, listOf(red to 1f / 3f, white to 1f / 3f, 0xFF171796.toInt() to 1f / 3f))
            "CO" -> drawHStripes(c, w, h, listOf(yellow to 0.5f, royalBlue to 0.25f, red to 0.25f))
            "TH" -> drawHStripes(c, w, h, listOf(red to 1f / 6f, white to 1f / 6f, navy to 2f / 6f, white to 1f / 6f, red to 1f / 6f))
            "MY" -> {
                val sh = h / 14f
                for (i in 0 until 14) {
                    fillRect(c, 0f, i * sh, w, (i + 1) * sh + 1f, if (i % 2 == 0) 0xFFCC0001.toInt() else white)
                }
                fillRect(c, 0f, 0f, w * 0.48f, sh * 8f, 0xFF010066.toInt())
                c.drawCircle(w * 0.19f, sh * 4f, sh * 2.5f, paint(yellow))
                c.drawCircle(w * 0.22f, sh * 4f, sh * 2.2f, paint(0xFF010066.toInt()))
                drawStar(c, w * 0.31f, sh * 4f, sh * 1.9f, sh * 0.85f, 14, yellow)
            }
            "AM" -> drawHStripes(c, w, h, listOf(red to 1f / 3f, royalBlue to 1f / 3f, saffron to 1f / 3f))
            "AZ" -> {
                drawHStripes(c, w, h, listOf(0xFF00B5E2.toInt() to 1f / 3f, 0xFFEF3340.toInt() to 1f / 3f, 0xFF509E2F.toInt() to 1f / 3f))
                c.drawCircle(w * 0.48f, h * 0.50f, h * 0.12f, paint(white))
                c.drawCircle(w * 0.505f, h * 0.50f, h * 0.098f, paint(0xFFEF3340.toInt()))
                drawStar(c, w * 0.575f, h * 0.50f, h * 0.06f, h * 0.028f, 8, white)
            }
            "GE" -> {
                fillRect(c, 0f, 0f, w, h, white)
                fillRect(c, w * 0.43f, 0f, w * 0.57f, h, red)
                fillRect(c, 0f, h * 0.40f, w, h * 0.60f, red)
                val corners = listOf(0.21f to 0.20f, 0.79f to 0.20f, 0.21f to 0.80f, 0.79f to 0.80f)
                for ((cx, cy) in corners) {
                    fillRect(c, w * cx - h * 0.025f, h * cy - h * 0.08f, w * cx + h * 0.025f, h * cy + h * 0.08f, red)
                    fillRect(c, w * cx - h * 0.08f, h * cy - h * 0.025f, w * cx + h * 0.08f, h * cy + h * 0.025f, red)
                }
            }
            "EG" -> drawHStripes(c, w, h, listOf(0xFFCE1126.toInt() to 1f / 3f, white to 1f / 3f, black to 1f / 3f))
            "SA" -> {
                fillRect(c, 0f, 0f, w, h, 0xFF006C35.toInt())
                fillRect(c, w * 0.26f, h * 0.66f, w * 0.74f, h * 0.70f, white)
                fillRect(c, w * 0.24f, h * 0.36f, w * 0.76f, h * 0.56f, 0x44FFFFFF)
            }
            "PK" -> {
                drawVStripes(c, w, h, listOf(white to 0.25f, 0xFF01411C.toInt() to 0.75f))
                c.drawCircle(w * 0.60f, h * 0.50f, h * 0.24f, paint(white))
                c.drawCircle(w * 0.65f, h * 0.45f, h * 0.21f, paint(0xFF01411C.toInt()))
                drawStar(c, w * 0.69f, h * 0.37f, h * 0.085f, h * 0.036f, 5, white)
            }
            "QA" -> {
                fillRect(c, 0f, 0f, w, h, 0xFF8A1538.toInt())
                val saw = Path().apply {
                    moveTo(0f, 0f)
                    lineTo(w * 0.28f, 0f)
                    val teeth = 9
                    val step = h / teeth
                    for (i in 0 until teeth) {
                        lineTo(w * 0.36f, (i + 0.5f) * step)
                        lineTo(w * 0.28f, (i + 1f) * step)
                    }
                    lineTo(0f, h)
                    close()
                }
                c.drawPath(saw, paint(white))
            }
            "KZ" -> {
                fillRect(c, 0f, 0f, w, h, 0xFF00AFCA.toInt())
                drawStar(c, w * 0.50f, h * 0.48f, h * 0.22f, h * 0.14f, 32, 0xFFFEC50C.toInt())
                c.drawCircle(w * 0.50f, h * 0.48f, h * 0.14f, paint(0xFFFEC50C.toInt()))
            }
            else -> {
                // Render high-res regional indicator flag glyph onto a clean subtle canvas for any other ISO country
                val h1 = ((code[0].code * 31 + code[1].code * 17) % 360).toFloat()
                val c1 = android.graphics.Color.HSVToColor(floatArrayOf(h1, 0.55f, 0.55f))
                val c2 = android.graphics.Color.HSVToColor(floatArrayOf((h1 + 140f) % 360f, 0.45f, 0.45f))
                drawHStripes(c, w, h, listOf(c1 to 1f / 3f, white to 1f / 3f, c2 to 1f / 3f))
                val emoji = buildString {
                    appendCodePoint(0x1F1E6 + (code[0] - 'A'))
                    appendCodePoint(0x1F1E6 + (code[1] - 'A'))
                }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = h * 0.92f
                    textAlign = Paint.Align.CENTER
                }
                val fm = textPaint.fontMetrics
                val baseline = (h - fm.ascent - fm.descent) * 0.5f
                c.drawText(emoji, w * 0.50f, baseline, textPaint)
            }
        }
    }
}
