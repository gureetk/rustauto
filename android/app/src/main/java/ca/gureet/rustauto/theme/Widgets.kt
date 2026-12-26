package ca.gureet.rustauto.theme

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.Log
import kotlin.math.roundToInt

/**
 * Draws the design's widget card: a rounded card in [CarTheme.surface] with
 * a soft shadow under it and a hairline edge. One instance per painter; GL
 * thread only.
 */
class WidgetCards {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /**
     * A card over [area] with [corner] radius; [unit] is pixels per dp. With
     * no corners it's a full-screen app's background: solid, and flat.
     */
    fun draw(canvas: Canvas, area: RectF, corner: Float, theme: CarTheme, unit: Float) {
        if (corner <= 0f) {
            fill.color = theme.solidSurface
            canvas.drawRect(area, fill)
            return
        }
        shadow(canvas, area, corner, theme, unit)
        fill.color = theme.surface
        canvas.drawRoundRect(area, corner, corner, fill)
        edge.color = theme.outline
        edge.strokeWidth = unit.coerceAtLeast(1f)
        val inset = edge.strokeWidth / 2f
        canvas.drawRoundRect(area.left + inset, area.top + inset, area.right - inset, area.bottom - inset, corner, corner, edge)
    }

    /**
     * Just the shadow, for cards that paint their own fill (the music
     * widgets). One shadow layer standing in for the design's two: Skia
     * draws a blurred round rect quickly in software.
     */
    fun shadow(canvas: Canvas, area: RectF, corner: Float, theme: CarTheme, unit: Float) {
        fill.color = theme.keyShadow
        fill.setShadowLayer(6f * unit, 0f, 2f * unit, theme.keyShadow)
        // Drawn slightly inside so the shadow's own fill never shows past the card's edge.
        canvas.drawRoundRect(area.left + 1f, area.top + 1f, area.right - 1f, area.bottom - 1f, corner, corner, fill)
        fill.clearShadowLayer()
    }
}

/**
 * The music widgets' background: the album art shrunk, blurred, a little
 * more colourful, and cached per track. Painter thread only.
 */
class ArtBackdrop {
    private var source: Bitmap? = null
    private var blurred: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()

    /** The blurred [art], made once per bitmap. Null without art. */
    fun of(art: Bitmap?): Bitmap? {
        if (art == null || art.isRecycled || art.width <= 0 || art.height <= 0) return null
        if (art === source) return blurred
        source = art
        blurred = try {
            val small = Bitmap.createScaledBitmap(art, SIZE, SIZE, true)
            val pixels = IntArray(SIZE * SIZE)
            small.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
            if (small !== art) small.recycle()
            Blur.boxBlur(pixels, SIZE, SIZE, RADIUS)
            Blur.saturate(pixels, SATURATION)
            Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888)
        } catch (e: RuntimeException) {
            Log.w("rustauto", "couldn't blur the album art", e)
            null
        }
        return blurred
    }

    /**
     * Fills the rounded [area] with [art] blurred to cover it (a little
     * beyond, as the design's blur bleeds past the card), dimmed by half.
     * Without art, the plain music card colour. With [opacity] under 1 the
     * art (or colour) lets what's behind show through, and the dimming
     * stays, so white text still reads over a bright map.
     */
    fun draw(canvas: Canvas, art: Bitmap?, area: RectF, corner: Float, opacity: Float = 1f) {
        val backdrop = of(art)
        val alpha = (opacity.coerceIn(0f, 1f) * 255f).roundToInt()
        if (backdrop == null) {
            fill.color = (CarTheme.MUSIC_BASE and 0x00FFFFFF) or (alpha shl 24)
            canvas.drawRoundRect(area, corner, corner, fill)
            return
        }
        val cover = maxOf(area.width(), area.height()) * BLEED / SIZE
        matrix.setScale(cover, cover)
        matrix.postTranslate(area.centerX() - SIZE * cover / 2f, area.centerY() - SIZE * cover / 2f)
        val shader = BitmapShader(backdrop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        paint.alpha = alpha
        canvas.drawRoundRect(area, corner, corner, paint)
        paint.shader = null
        fill.color = CarTheme.MUSIC_DIM
        canvas.drawRoundRect(area, corner, corner, fill)
    }

    private companion object {
        const val SIZE = 40
        const val RADIUS = 3
        const val SATURATION = 1.15f
        /** How far past the card the art reaches before it's cut off. */
        const val BLEED = 1.25f
    }
}
