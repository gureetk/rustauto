package ca.gureet.rustauto.template

import ca.gureet.rustauto.carhost.CarApps

/**
 * How to recognise the buttons of one navigation app that rustauto draws in
 * a place of their own: Search as a search box, End in the turn card's ETA
 * row. The Car App Library doesn't say what a button does, so these are
 * guesses from how it looks, and each app's are written for that app alone.
 * An app without rules ([NONE]) gets ordinary buttons, which always work.
 */
class ButtonRules private constructor(
    /** The app's Search action, in its action strip. */
    val isSearch: (ScreenAction) -> Boolean,
    /** The app's End navigation action, in its action strip. */
    val isEnd: (ScreenAction) -> Boolean,
) {
    companion object {
        val NONE = ButtonRules(isSearch = { false }, isEnd = { false })

        /**
         * Vela Maps. Search is titled "Search", or on a small map has no
         * title but an icon named for it (`ic_car_search`). End is a primary
         * icon on a coloured background, the red X.
         */
        private val VELA = ButtonRules(
            isSearch = { action ->
                action.title?.contains("search", ignoreCase = true) == true ||
                    (action.title.isNullOrEmpty() && action.icon?.name?.contains("search", ignoreCase = true) == true)
            },
            isEnd = { action ->
                action.kind == ActionKind.CUSTOM && action.primary && action.background != null &&
                    action.title.isNullOrEmpty() && action.icon != null
            },
        )

        private val BY_PACKAGE = mapOf(CarApps.VELA_PACKAGE to VELA, CarApps.VELA_TEST_PACKAGE to VELA)

        /** The rules for the app [packageName]. */
        fun of(packageName: String?): ButtonRules = BY_PACKAGE[packageName] ?: NONE
    }
}
