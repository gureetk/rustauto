package ca.gureet.rustauto.template

import ca.gureet.rustauto.carhost.CarApps

/**
 * How to recognise the buttons of one navigation app that rustauto draws in
 * a place of their own: Search as a search box, End on the trip card. The
 * Car App Library doesn't say what a button does, so these are guesses from
 * how it looks, and each app's are written for that app alone. An app
 * without rules ([NONE]) gets ordinary buttons, which always work.
 */
class ButtonRules private constructor(
    /** The app's Search action, in its action strip. */
    val isSearch: (ScreenAction) -> Boolean,
    /** The app's End navigation action, in its action strip. */
    val isEnd: (ScreenAction) -> Boolean,
    /** One of the app's zoom buttons, among its map buttons. */
    private val isZoom: (ScreenAction) -> Boolean = { false },
) {
    /**
     * Whether rustauto adds a button to look around the map: only for an app
     * known to move its map on `onScroll`.
     */
    val canMove: Boolean get() = this !== NONE

    /**
     * Whether the app shows [mapActions] without zoom buttons among them, so
     * rustauto adds its own. Not when one of them can't be told apart: two
     * pairs of zoom buttons would be worse than none.
     */
    fun lacksZoom(mapActions: List<ScreenAction>): Boolean =
        this !== NONE && mapActions.isNotEmpty() && mapActions.all { it.icon?.name != null } && mapActions.none(isZoom)

    companion object {
        val NONE = ButtonRules(isSearch = { false }, isEnd = { false })

        /**
         * Vela Maps. Search is titled "Search", or on a small map has no
         * title but an icon named for it (`ic_car_search`). End is an icon
         * alone, `ic_car_close`; before December 2026 it was a primary action
         * on a red background. It has zoom buttons (`ic_car_zoom_in`) on
         * every map but the drive's.
         */
        private val VELA = ButtonRules(
            isSearch = { action ->
                action.title?.contains("search", ignoreCase = true) == true ||
                    (action.title.isNullOrEmpty() && action.icon?.name?.contains("search", ignoreCase = true) == true)
            },
            isEnd = { action ->
                action.kind == ActionKind.CUSTOM && action.title.isNullOrEmpty() && action.icon != null &&
                    (action.icon.name?.contains("close", ignoreCase = true) == true || (action.primary && action.background != null))
            },
            isZoom = { action -> action.icon?.name?.contains("zoom", ignoreCase = true) == true },
        )

        private val BY_PACKAGE = mapOf(CarApps.VELA_PACKAGE to VELA, CarApps.VELA_TEST_PACKAGE to VELA)

        /** The rules for the app [packageName]. */
        fun of(packageName: String?): ButtonRules = BY_PACKAGE[packageName] ?: NONE
    }
}
