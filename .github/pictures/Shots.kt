package ca.gureet.rustauto

import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import ca.gureet.rustauto.dashboard.*
import ca.gureet.rustauto.media.*
import ca.gureet.rustauto.overlay.*
import ca.gureet.rustauto.projection.*
import ca.gureet.rustauto.theme.CarTheme
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Temporary: pictures of the navigation cards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Shots {
    private val out = File(System.getenv("SHOTS")!!).apply { mkdirs() }

    private fun save(b: Bitmap, name: String) = File(out, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }

    private fun image(b: Bitmap) = AppImage(BitmapDrawable(RuntimeEnvironment.getApplication().resources, b), null)

    /** Vela's car arrow (NavGlyphs) for a right or left turn. */
    private fun arrow(left: Boolean): AppImage {
        val b = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val s = 128 / 96f
        if (left) c.scale(-1f, 1f, 64f, 64f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 8 * s; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        c.drawPath(Path().apply { moveTo(38 * s, 76 * s); lineTo(38 * s, 46 * s); quadTo(38 * s, 34 * s, 50 * s, 34 * s); lineTo(64 * s, 34 * s) }, p)
        p.style = Paint.Style.FILL
        c.drawPath(Path().apply { moveTo(78 * s, 34 * s); lineTo(62 * s, 23 * s); lineTo(62 * s, 45 * s); close() }, p)
        return image(b)
    }

    /** Lanes in the colours of Vela's: straight, straight, right (lit). */
    private fun lanes(): AppImage {
        val b = Bitmap.createBitmap(380, 130, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        for (i in 0..2) {
            val lit = i == 2
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (lit) Color.WHITE else Color.parseColor("#80868B"); style = Paint.Style.STROKE; strokeWidth = 13f }
            val x = 70f + 105 * i
            if (lit) c.drawPath(Path().apply { moveTo(x, 125f); lineTo(x, 65f); lineTo(x + 45, 65f) }, p) else c.drawLine(x, 125f, x, 25f, p)
            p.style = Paint.Style.FILL
            c.drawPath(if (lit) Path().apply { moveTo(x + 70, 65f); lineTo(x + 42, 42f); lineTo(x + 42, 88f); close() } else Path().apply { moveTo(x, 5f); lineTo(x - 23, 33f); lineTo(x + 23, 33f); close() }, p)
        }
        return image(b)
    }

    private fun map(c: Canvas, w: Int, h: Int, night: Boolean) {
        c.drawColor(if (night) 0xFF22303C.toInt() else 0xFFE8EDE6.toInt())
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = if (night) 0xFF3C4E5E.toInt() else Color.WHITE }
        for (i in -2..14) { p.strokeWidth = if (i % 3 == 0) 18f else 8f; c.drawLine(i * 150f, 0f, i * 150f + 120, h.toFloat(), p); c.drawLine(0f, i * 110f, w.toFloat(), i * 110f - 70, p) }
        p.color = 0xFF4285F4.toInt(); p.strokeWidth = 16f
        c.drawPath(Path().apply { moveTo(w * .56f, h.toFloat()); lineTo(w * .55f, h * .55f); lineTo(w * .7f, h * .45f) }, p)
    }

    private val green = Color.rgb(129, 201, 149)
    private fun step(left: Boolean, distance: String?, vararg text: String) = StepCard(image = arrow(left), glyph = ManeuverGlyph(ManeuverGlyph.Shape.ARROW, if (left) -90 else 90), distance = distance, text = text.toList())

    private fun nav(lanes: Boolean) = NavDisplay(
        Guidance.Routing(step(false, "0.3 mi", "Turn right onto Russell Blvd", "Russell Blvd"), step(true, null, "Turn left onto Anderson Rd", "Anderson Rd"), if (lanes) lanes() else null, false),
        Eta("12 min", "4.6 mi", "10:42", green),
    )

    private fun screen(name: String, w: Int, h: Int, dpi: Int, night: Boolean, nav: NavDisplay, opacity: Float = 1f) {
        val layout = DashboardLayout.compute(w, h, dpi, DashboardMode.FULL, PlayerPosition.HIDDEN, nav.parts.copy(end = true), hasMedia = false)
        val painter = DashboardPainter()
        painter.show(DashboardFrame(layout, nav, null, 0, true, "10:30", null, turnCardOpacity = opacity, theme = CarTheme.of(night)))
        val widgets = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        painter.paint(Canvas(widgets))
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        map(c, w, h, night)
        c.drawBitmap(widgets, 0f, 0f, null)
        save(b, name)
    }

    @Test
    fun screens() {
        for (night in listOf(false, true)) {
            val t = if (night) "night" else "day"
            screen("screen-$t", 1280, 768, 256, night, nav(true))
        }
        val exit = NavDisplay(Guidance.Routing(step(false, "1.2 mi", "Exit 72B toward CA 113 N, Woodland", "Exit 72B toward CA 113 N", "CA 113 N / Woodland", "CA 113 N"), null, null, false), Eta("1 h 25 min", "85.3 mi", "10:42 PM", Color.rgb(253, 214, 99)))
        screen("exit-day", 800, 480, 160, false, exit)
        screen("exit-night", 800, 480, 160, true, exit)
        val long = NavDisplay(Guidance.Routing(step(true, "500 ft", "Turn left onto Martin Luther King Jr Blvd", "Martin Luther King Jr Blvd"), step(false, null, "Turn right onto West Covell Boulevard Extension", "West Covell Boulevard Extension"), lanes(), false), Eta("8 min", "2.1 mi", "10:42", Color.rgb(242, 139, 130)))
        screen("long-day", 800, 480, 160, false, long)
        screen("seethrough-night", 800, 480, 160, true, long, 0.4f)
        screen("message-night", 800, 480, 160, true, NavDisplay(Guidance.Message(listOf("Rerouting"), listOf("The route is 300 ft to your left"), null), Eta("8 min", "2.1 mi", "10:42", null)))
    }

    @Test
    fun pills() {
        val b = Bitmap.createBitmap(1200, 380, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        map(c, 1200, 380, true)
        val font = Typeface.createFromFile(System.getenv("FONT")!!)
        val turn = step(true, "200 m", "J St")
        val eta = Eta("9 min", "3.9 km", "07:43", green)
        listOf(TripPill(turn, eta), TripPill(turn, null), TripPill(null, eta)).forEachIndexed { i, trip ->
            val p = TripPillPainter(font)
            p.show(trip, DriverMapLayout.of(1200, 700, CoveredEdges(), pill = true))
            val one = Bitmap.createBitmap(1200, 700, Bitmap.Config.ARGB_8888)
            p.paint(Canvas(one))
            c.drawBitmap(one, 0f, -575f + i * 120, null)
        }
        save(b, "pills")
    }
}
