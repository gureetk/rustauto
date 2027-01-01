package ca.gureet.rustauto.theme

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.PathParser

/** A one-colour icon in a 24x24 square, drawn by [IconPainter]. */
interface CarIcon {
    val path: Path

    /** A solid shape; otherwise its lines are stroked 2 units wide with round ends. */
    val filled: Boolean get() = true
}

/** Draws [CarIcon]s. One per painter; GL thread only. */
class IconPainter {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = STROKE
    }

    /** Draws [icon] [size] pixels across, centred on ([cx], [cy]), in [color] made [alpha] (0 to 255) as opaque. */
    fun draw(canvas: Canvas, icon: CarIcon, cx: Float, cy: Float, size: Float, color: Int, alpha: Int = 255) {
        val paint = if (icon.filled) fill else stroke
        paint.color = color
        paint.alpha = alpha * Color.alpha(color) / 255
        canvas.save()
        canvas.translate(cx - size / 2f, cy - size / 2f)
        canvas.scale(size / UNITS, size / UNITS)
        canvas.drawPath(icon.path, paint)
        canvas.restore()
    }

    private companion object {
        const val UNITS = 24f
        const val STROKE = 2f
    }
}

/** The glyphs of the media screen and the car app's screen (Material shapes, and the transport buttons). */
enum class Glyph(data: String) : CarIcon {
    BACK("M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z"),
    CHEVRON("M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z"),
    CHEVRON_DOWN("M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6 1.41-1.41z"),
    SEARCH(
        "M15.5 14h-.79l-.28-.27C15.41 12.59 16 11.11 16 9.5 16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16" +
            "c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5z" +
            "M9.5 14C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z",
    ),
    BROWSE("M3 13h2v-2H3v2zm0 4h2v-2H3v2zm0-8h2V7H3v2zm4 4h14v-2H7v2zm0 4h14v-2H7v2zM7 7v2h14V7H7z"),
    QUEUE(
        "M15 6H3v2h12V6zm0 4H3v2h12v-2zM3 16h8v-2H3v2zM17 6v8.18c-.31-.11-.65-.18-1-.18-1.66 0-3 1.34-3 3s1.34 3 3 3 " +
            "3-1.34 3-3V8h3V6h-5z",
    ),
    EQUALIZER("M10 20h4V4h-4v16zm-6 0h4v-8H4v8zM16 9v11h4V9h-4z"),
    MUSIC("M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z"),
    FOLDER("M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z"),
    DOWNLOADED("M5 18h14v2H5v-2zm4.6-2.7L5 10.7l2-1.9 2.6 2.6L17 4l2 2-9.4 9.3z"),
    CHECK("M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z"),
    PLAY("M8 5.5v13l11-6.5z"),
    PAUSE("M6 5h4v14H6zM14 5h4v14h-4z"),
    NEXT("M5.5 6v12l9-6zM16 6h2.5v12H16z"),
    PREVIOUS("M18.5 6v12l-9-6zM5.5 6h2.5v12H5.5z"),
    BACKSPACE(
        "M22 3H7c-0.69 0-1.23 0.35-1.59 0.88L0 12l5.41 8.11c0.36 0.53 0.9 0.89 1.59 0.89h15c1.1 0 2-0.9 2-2V5c0-1.1-0.9-2-2-2z" +
            "M22 19H7.07L2.4 12l4.66-7H22v14z" +
            "M10.41 17L14 13.41 17.59 17 19 15.59 15.41 12 19 8.41 17.59 7 14 10.59 10.41 7 9 8.41 12.59 12 9 15.59z",
    ),
    ADD("M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"),
    REMOVE("M19 13H5v-2h14v2z"),
    PAN("M10 9h4V6h3l-5-5-5 5h3v3zm-1 1H6V7l-5 5 5 5v-3h3v-4zm14 2l-5-5v3h-3v4h3v3l5-5zm-9 3h-4v3H7l5 5 5-5h-3v-3z"),
    /** Material's navigation arrow, for Go. */
    NAVIGATE("M12 2L4.5 20.29l.71.71L12 18l6.79 3 .71-.71z"),
    ;

    override val path: Path = PathParser.createPathFromPathData(data).apply { fillType = Path.FillType.EVEN_ODD }
}
