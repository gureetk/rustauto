package ca.gureet.rustauto.template

import android.graphics.drawable.ColorDrawable
import ca.gureet.rustauto.carhost.CarApps
import ca.gureet.rustauto.overlay.AppImage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonRulesTest {
    private val vela = ButtonRules.of(CarApps.VELA_PACKAGE)

    private fun icon(name: String?) = ScreenAction(ActionKind.CUSTOM, 1, icon = AppImage(ColorDrawable(), null, name))

    @Test
    fun velasEndIsItsCloseIconOrTheOlderRedButton() {
        assertTrue(vela.isEnd(icon("ic_car_close")))
        assertTrue(vela.isEnd(icon("ic_car_close").copy(primary = true, background = 0xFFFF0000.toInt())))
        // Before the icon's name could be read, its colour said it.
        assertTrue(vela.isEnd(icon(null).copy(primary = true, background = 0xFFFF0000.toInt())))
        // Volume, and the arrival card's Done.
        assertFalse(vela.isEnd(icon("ic_car_unmute")))
        assertFalse(vela.isEnd(icon(null)))
        assertFalse(vela.isEnd(ScreenAction(ActionKind.CUSTOM, 1, title = "Done", primary = true)))
        assertFalse(ButtonRules.NONE.isEnd(icon("ic_car_close")))
    }

    @Test
    fun zoomIsMissingOnlyWhenEveryButtonIsKnownNotToBeIt() {
        val drive = listOf(icon("ic_car_recenter"), icon("ic_car_overview"))
        assertTrue(vela.lacksZoom(drive))
        assertFalse(vela.lacksZoom(drive + icon("ic_car_zoom_in")))
        assertFalse(vela.lacksZoom(drive + icon(null)))
        assertFalse(vela.lacksZoom(emptyList()))
        assertFalse(ButtonRules.NONE.lacksZoom(drive))
    }
}
