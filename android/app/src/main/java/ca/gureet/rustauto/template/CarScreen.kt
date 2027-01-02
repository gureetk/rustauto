package ca.gureet.rustauto.template

import ca.gureet.rustauto.overlay.AppImage

/**
 * One screen of a car app as rustauto draws it: what the app's current
 * template (`PlaceListNavigationTemplate`, `ListTemplate`, `SearchTemplate`
 * and so on) asks the host to show. Car apps don't draw their own buttons,
 * lists or search; they describe them, and the host (Android Auto, or here
 * rustauto) draws them and sends taps back.
 *
 * Read from the app's template by `carhost/TemplateReader`, with text
 * already formatted and images loaded. A tap goes back to the app through a
 * handle: an index into the listeners the bridge kept from the same
 * template ([TemplateTap]).
 */
data class CarScreen(
    /** The template's class name, for the log. */
    val template: String,
    /** The app's id for this screen. A new id is a new screen: scrolling and the keyboard start over. */
    val id: String,
    val kind: ScreenKind,
    val header: ScreenHeader? = null,
    /** The action strip: top right of the map, or at the end of a full-screen template's header. */
    val actions: List<ScreenAction> = emptyList(),
    /** Map buttons (re-centre, zoom), down the right side of the map. */
    val mapActions: List<ScreenAction> = emptyList(),
    val list: ScreenList? = null,
    val message: ScreenMessage? = null,
    val search: ScreenSearch? = null,
    /** Big buttons under the content: a route preview's navigate button, a message's actions. */
    val buttons: List<ScreenAction> = emptyList(),
    /** The app is still loading what goes in the content. */
    val loading: Boolean = false,
) {
    /** One line for logcat. */
    fun describe(): String = buildString {
        append(template)
        if (header?.title != null) append(" with a title")
        list?.let { append(", ").append(it.rows.count { r -> !r.section }).append(" rows") }
        if (search != null) append(", search")
        message?.let { append(", message of ").append(it.text.length).append(" characters") }
        if (buttons.isNotEmpty()) append(", ").append(buttons.size).append(" buttons")
        if (actions.isNotEmpty()) append(", ").append(actions.size).append(" actions")
        if (mapActions.isNotEmpty()) append(", ").append(mapActions.size).append(" map buttons")
        if (loading) append(", loading")
    }
}

enum class ScreenKind {
    /** The map with buttons over it, and the turn card while navigating (`NavigationTemplate`). */
    MAP,

    /** The map with a card of content over its left side (place list, route preview, map with content). */
    MAP_WITH_CARD,

    /** Content covering the map: lists, search, messages, settings. */
    FULL,
}

data class ScreenHeader(
    val title: String?,
    /** Back, the app's icon, or nothing. */
    val start: ScreenAction? = null,
    /** Buttons at the end of the header (`Header.endHeaderActions`). */
    val end: List<ScreenAction> = emptyList(),
)

/** A button the app asked for. */
data class ScreenAction(
    val kind: ActionKind,
    /** Its click listener in the bridge, or [Handle.NONE]. Back needs none. */
    val handle: Int = Handle.NONE,
    val title: String? = null,
    val icon: AppImage? = null,
    /** The app's background colour (ARGB), e.g. red for End. */
    val background: Int? = null,
    /** `Action.FLAG_PRIMARY`: drawn in the accent colour. */
    val primary: Boolean = false,
    val enabled: Boolean = true,
    /** A route preview's navigate action (Go): drawn with a direction arrow when it has no icon. */
    val navigate: Boolean = false,
) {
    /** Something rustauto can show: a title or an icon, or a standard action with its own glyph. */
    val drawable: Boolean get() = kind != ActionKind.CUSTOM || !title.isNullOrEmpty() || icon != null

    fun describe(): String = when (kind) {
        ActionKind.BACK -> "back"
        ActionKind.APP_ICON -> "app icon"
        ActionKind.PAN -> "pan"
        ActionKind.ZOOM_IN -> "zoom in"
        ActionKind.ZOOM_OUT -> "zoom out"
        ActionKind.MOVE -> "move the map"
        ActionKind.CUSTOM -> "button $handle"
    }
}

enum class ActionKind {
    CUSTOM,
    BACK,
    APP_ICON,

    /** The app's own pan button, for a host without touch. Not drawn. */
    PAN,

    // rustauto's own map buttons, in the app's pill ([ButtonRules]).
    ZOOM_IN,
    ZOOM_OUT,

    /** Shows and hides the arrows that move the map ([PanPad]). */
    MOVE,
}

data class ScreenList(
    val rows: List<ScreenRow>,
    /** Rows are choices (route preview): one is highlighted and a tap selects it. */
    val selectable: Boolean = false,
    val selected: Int = 0,
    /** The list's `OnSelectedListener`, or [Handle.NONE]. */
    val selectHandle: Int = Handle.NONE,
    /** The list's `OnItemVisibilityChangedListener`, or [Handle.NONE]. */
    val visibilityHandle: Int = Handle.NONE,
    /** Shown when there are no rows. */
    val empty: String? = null,
)

data class ScreenRow(
    /** Position in the app's list, for selection and visibility; -1 for a section title. */
    val index: Int,
    val title: String,
    /** Lines under the title, at most two are shown. */
    val texts: List<String> = emptyList(),
    val image: AppImage? = null,
    val imageSize: RowImageSize = RowImageSize.ICON,
    /** Draw the image in one colour, as Android Auto does for `Row.IMAGE_TYPE_ICON`. */
    val tintImage: Boolean = true,
    /** The label of the row's place marker (e.g. "1"), drawn when there's no image. */
    val marker: String? = null,
    /** The row's click listener, or [Handle.NONE]. */
    val handle: Int = Handle.NONE,
    val toggle: ScreenToggle? = null,
    /** Opens another list: drawn with a chevron. */
    val browsable: Boolean = false,
    /** `Row.getNumericDecoration()`, or null. */
    val decoration: Int? = null,
    val enabled: Boolean = true,
    /** A section title between rows, not a row. */
    val section: Boolean = false,
    /** The trip figures in the row's spans, for a route choice; null when it has none. */
    val route: RouteInfo? = null,
) {
    /** Whether a tap on the row does something. */
    fun tappable(list: ScreenList): Boolean =
        !section && enabled && (handle != Handle.NONE || toggle != null || list.selectable)
}

data class ScreenToggle(val checked: Boolean, val handle: Int, val enabled: Boolean = true)

/**
 * A row's trip figures, from its duration and distance spans: what a route
 * preview's rows are made of. Drawn as Android Auto and Google Maps draw a
 * route choice, the time large and the distance and road under it.
 */
data class RouteInfo(
    val duration: String?,
    val distance: String?,
    /** The row's other words: its title (usually the road it goes by) and text that isn't a figure. */
    val notes: List<String> = emptyList(),
) {
    /** The big line: the time, or the distance when there's no time. */
    val headline: String get() = duration ?: distance.orEmpty()

    /** The line under it: the distance (when the time is the headline), then the notes, except [skip]. */
    fun detail(skip: String? = null): String =
        (listOfNotNull(distance.takeIf { duration != null }) + notes.filter { it != skip }).joinToString(" · ")

    companion object {
        private const val SEPARATORS = " \u00b7\u2022|,/-\u2013\u2014"

        /**
         * What's left of a text once its figures are taken out, or null if
         * that's only separators ("  ·  " around two spans).
         */
        fun note(rest: String): String? {
            val text = rest.replace(Regex("\\s+"), " ").trim { it in SEPARATORS }
            return text.ifEmpty { null }
        }
    }
}

/** `Row.IMAGE_TYPE_*`: how big the row's image is drawn. */
enum class RowImageSize { ICON, SMALL, LARGE }

/** A message screen's body (`MessageTemplate`, `LongMessageTemplate`). */
data class ScreenMessage(val text: String, val icon: AppImage? = null, val tintIcon: Boolean = false)

/** `SearchTemplate`: a search box the driver types into with rustauto's keyboard. */
data class ScreenSearch(
    /** The app's `SearchCallback`. */
    val handle: Int,
    val hint: String? = null,
    val initialText: String = "",
    /** Open the keyboard as soon as the screen shows. */
    val showKeyboard: Boolean = false,
)

object Handle {
    const val NONE = -1
}

/** What a tap on a template asks the app to do; carried out by the bridge. */
sealed interface TemplateTap {
    data class Click(val handle: Int) : TemplateTap

    /** The header's back button: `IAppManager.onBackPressed()`. */
    data object Back : TemplateTap

    data class Toggle(val handle: Int, val checked: Boolean) : TemplateTap

    data class Select(val handle: Int, val index: Int) : TemplateTap

    data class SearchChanged(val handle: Int, val text: String) : TemplateTap

    data class SearchSubmitted(val handle: Int, val text: String) : TemplateTap

    /** Rows [start] (inclusive) to [end] (exclusive) are on screen. */
    data class Visible(val handle: Int, val start: Int, val end: Int) : TemplateTap
}
