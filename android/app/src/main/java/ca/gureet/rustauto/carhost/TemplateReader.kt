@file:Suppress("DEPRECATION")

package ca.gureet.rustauto.carhost

import android.content.Context
import android.content.pm.PackageManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarText
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.LongMessageTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.PlaceMarker
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapTemplate
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.PlaceListNavigationTemplate
import androidx.car.app.navigation.model.RoutePreviewNavigationTemplate
import ca.gureet.rustauto.overlay.AppImage
import ca.gureet.rustauto.template.ActionKind
import ca.gureet.rustauto.template.CarScreen
import ca.gureet.rustauto.template.Handle
import ca.gureet.rustauto.template.RowImageSize
import ca.gureet.rustauto.template.ScreenAction
import ca.gureet.rustauto.template.ScreenHeader
import ca.gureet.rustauto.template.ScreenKind
import ca.gureet.rustauto.template.ScreenList
import ca.gureet.rustauto.template.ScreenMessage
import ca.gureet.rustauto.template.ScreenRow
import ca.gureet.rustauto.template.ScreenSearch
import ca.gureet.rustauto.template.ScreenToggle

/**
 * The listeners a [CarScreen]'s handles point at: the click, toggle,
 * selection, visibility and search delegates from the template it was read
 * from. A handle is an index into this list.
 */
internal class TemplateHandles {
    private val delegates = ArrayList<Any>()

    /** Keeps [delegate] and returns its handle, or [Handle.NONE] for null. */
    fun add(delegate: Any?): Int {
        if (delegate == null) return Handle.NONE
        delegates += delegate
        return delegates.lastIndex
    }

    operator fun get(handle: Int): Any? = delegates.getOrNull(handle)
}

/** A screen and the listeners its handles point at. */
internal class ReadScreen(val screen: CarScreen, val handles: TemplateHandles)

/**
 * Turns a car app's template into the [CarScreen] rustauto draws, for every
 * template a navigation app can send: the navigation template's action
 * strips, place lists, route previews, map with content, lists, search,
 * messages, panes and grids. Anything else becomes a message saying rustauto
 * can't show it yet, with a back button.
 *
 * Handles are numbered in the order the template lists its parts, so the
 * same template read twice gives an equal screen (and isn't painted again).
 *
 * Main thread only.
 */
internal class TemplateReader(
    private val context: Context,
    private val content: AppContent,
    private val appPackage: String,
) {
    private var appIcon: AppImage? = null
    private var appIconLoaded = false

    fun read(template: Template, id: String): ReadScreen {
        val handles = TemplateHandles()
        val screen = Reading(handles).screen(template, id)
        return ReadScreen(screen, handles)
    }

    /** One read: every handle goes into [handles]. */
    private inner class Reading(val handles: TemplateHandles) {
        fun screen(template: Template, id: String): CarScreen {
            val name = template.javaClass.simpleName
            return when (template) {
                is NavigationTemplate -> CarScreen(
                    template = name,
                    id = id,
                    kind = ScreenKind.MAP,
                    actions = strip(template.actionStrip),
                    mapActions = strip(template.mapActionStrip),
                )
                is PlaceListNavigationTemplate -> CarScreen(
                    template = name,
                    id = id,
                    kind = ScreenKind.MAP_WITH_CARD,
                    header = header(template.header, template.title, template.headerAction),
                    actions = strip(template.actionStrip),
                    mapActions = strip(template.mapActionStrip),
                    list = list(template.itemList),
                    loading = template.isLoading,
                )
                is RoutePreviewNavigationTemplate -> CarScreen(
                    template = name,
                    id = id,
                    kind = ScreenKind.MAP_WITH_CARD,
                    header = header(template.header, template.title, template.headerAction),
                    actions = strip(template.actionStrip),
                    mapActions = strip(template.mapActionStrip),
                    list = list(template.itemList),
                    buttons = listOfNotNull(action(template.navigateAction, primary = true)?.copy(navigate = true)),
                    loading = template.isLoading,
                )
                is MapWithContentTemplate -> mapWithContent(template, name, id)
                is MapTemplate -> CarScreen(
                    template = name,
                    id = id,
                    kind = ScreenKind.MAP_WITH_CARD,
                    header = header(template.header, null, null),
                    actions = strip(template.actionStrip),
                    mapActions = strip(template.mapController?.mapActionStrip),
                    list = list(template.itemList) ?: template.pane?.let { paneRows(it) },
                    buttons = template.pane?.actions.orEmpty().mapNotNull { action(it) },
                    loading = template.pane?.isLoading == true,
                )
                else -> content(template, name, id, ScreenKind.FULL)
            }
        }

        /** The map with a content template (list, pane, grid or message) in a card over it. */
        private fun mapWithContent(template: MapWithContentTemplate, name: String, id: String): CarScreen {
            val inner = content(template.contentTemplate, name, id, ScreenKind.MAP_WITH_CARD)
            return inner.copy(
                actions = strip(template.actionStrip) + inner.actions,
                mapActions = strip(template.mapController?.mapActionStrip),
            )
        }

        /** Templates without a map of their own. */
        fun content(template: Template, name: String, id: String, kind: ScreenKind): CarScreen = when (template) {
            is ListTemplate -> CarScreen(
                template = name,
                id = id,
                kind = kind,
                header = header(template.header, template.title, template.headerAction),
                actions = strip(template.actionStrip),
                list = list(template.singleList) ?: sections(template.sectionedLists),
                buttons = template.actions.mapNotNull { action(it) },
                loading = template.isLoading,
            )
            is SearchTemplate -> CarScreen(
                template = name,
                id = id,
                kind = ScreenKind.FULL,
                header = header(null, null, template.headerAction),
                actions = strip(template.actionStrip),
                list = list(template.itemList),
                search = ScreenSearch(
                    handle = handles.add(template.searchCallbackDelegate),
                    hint = template.searchHint,
                    initialText = template.initialSearchText.orEmpty(),
                    showKeyboard = template.isShowKeyboardByDefault,
                ),
                loading = template.isLoading,
            )
            is MessageTemplate -> CarScreen(
                template = name,
                id = id,
                kind = kind,
                header = header(template.header, template.title, template.headerAction),
                actions = strip(template.actionStrip),
                message = ScreenMessage(content.text(template.message).orEmpty(), content.image(template.icon)),
                buttons = template.actions.mapNotNull { action(it) },
                loading = template.isLoading,
            )
            is LongMessageTemplate -> CarScreen(
                template = name,
                id = id,
                kind = kind,
                header = header(null, template.title, template.headerAction),
                actions = strip(template.actionStrip),
                message = ScreenMessage(content.text(template.message).orEmpty()),
                buttons = template.actions.mapNotNull { action(it) },
            )
            is PaneTemplate -> CarScreen(
                template = name,
                id = id,
                kind = kind,
                header = header(template.header, template.title, template.headerAction),
                actions = strip(template.actionStrip),
                list = paneRows(template.pane),
                buttons = template.pane.actions.mapNotNull { action(it) },
                loading = template.pane.isLoading,
            )
            is GridTemplate -> CarScreen(
                template = name,
                id = id,
                kind = kind,
                header = header(template.header, template.title, template.headerAction),
                actions = strip(template.actionStrip),
                list = list(template.singleList),
                buttons = template.actions.mapNotNull { action(it) },
                loading = template.isLoading,
            )
            else -> CarScreen(
                template = name,
                id = id,
                kind = ScreenKind.FULL,
                header = ScreenHeader(null, start = ScreenAction(ActionKind.BACK)),
                message = ScreenMessage("rustauto can't show this screen yet ($name)."),
            )
        }

        private fun header(header: Header?, title: CarText?, headerAction: Action?): ScreenHeader? {
            val text = content.text(header?.title ?: title)
            val start = action(header?.startHeaderAction ?: headerAction)
            val end = header?.endHeaderActions.orEmpty().mapNotNull { action(it) }
            if (text == null && start == null && end.isEmpty()) return null
            return ScreenHeader(text, start, end)
        }

        private fun strip(strip: ActionStrip?): List<ScreenAction> = strip?.actions.orEmpty().mapNotNull { action(it) }

        private fun action(action: Action?, primary: Boolean = false): ScreenAction? {
            if (action == null) return null
            val kind = when (action.type) {
                Action.TYPE_CUSTOM -> ActionKind.CUSTOM
                Action.TYPE_BACK -> ActionKind.BACK
                Action.TYPE_APP_ICON -> ActionKind.APP_ICON
                Action.TYPE_PAN -> ActionKind.PAN
                // Compose message and media playback need features rustauto doesn't have.
                else -> return null
            }
            return ScreenAction(
                kind = kind,
                handle = handles.add(action.onClickDelegate),
                title = content.text(action.title),
                icon = if (kind == ActionKind.APP_ICON) appIcon() else content.image(action.icon),
                background = content.background(action.backgroundColor),
                primary = primary || (action.flags and Action.FLAG_PRIMARY) != 0,
                enabled = action.isEnabled,
            )
        }

        private fun list(list: ItemList?): ScreenList? {
            if (list == null) return null
            val rows = list.items.mapIndexedNotNull { index, item ->
                when (item) {
                    is Row -> row(item, index)
                    is GridItem -> gridItem(item, index)
                    else -> null
                }
            }
            val select = list.onSelectedDelegate
            return ScreenList(
                rows = rows,
                selectable = select != null,
                selected = list.selectedIndex,
                selectHandle = handles.add(select),
                visibilityHandle = handles.add(list.onItemVisibilityChangedDelegate),
                empty = content.text(list.noItemsMessage),
            )
        }

        /** Sectioned lists as one list with a title row before each section. */
        private fun sections(sections: List<SectionedItemList>): ScreenList? {
            if (sections.isEmpty()) return null
            val rows = mutableListOf<ScreenRow>()
            for (section in sections) {
                content.text(section.header)?.let { rows += ScreenRow(index = -1, title = it, section = true) }
                section.itemList.items.forEachIndexed { index, item ->
                    when (item) {
                        is Row -> rows += row(item, index)
                        is GridItem -> rows += gridItem(item, index)
                    }
                }
            }
            return ScreenList(rows)
        }

        private fun paneRows(pane: Pane): ScreenList = ScreenList(pane.rows.mapIndexed { index, row -> row(row, index) })

        private fun row(row: Row, index: Int): ScreenRow {
            val marker = row.metadata?.place?.marker
            val ownImage = content.image(row.image)
            val image = ownImage ?: content.image(marker?.icon)
            val size = when {
                ownImage == null -> RowImageSize.SMALL
                row.rowImageType == Row.IMAGE_TYPE_LARGE -> RowImageSize.LARGE
                row.rowImageType == Row.IMAGE_TYPE_ICON -> RowImageSize.ICON
                else -> RowImageSize.SMALL
            }
            val toggle = row.toggle?.let {
                ScreenToggle(it.isChecked, handles.add(it.onCheckedChangeDelegate), it.isEnabled)
            }
            return ScreenRow(
                index = index,
                title = content.text(row.title).orEmpty(),
                texts = row.texts.mapNotNull { content.text(it) },
                image = image,
                imageSize = size,
                // Android Auto tints icon-type images; small and large ones keep their colours.
                tintImage = if (ownImage != null) row.rowImageType == Row.IMAGE_TYPE_ICON else marker?.iconType == PlaceMarker.TYPE_ICON,
                marker = if (image == null) content.text(marker?.label) else null,
                handle = handles.add(row.onClickDelegate),
                toggle = toggle,
                browsable = row.isBrowsable,
                decoration = row.numericDecoration.takeIf { it >= 0 },
                enabled = row.isEnabled,
                route = content.route(listOf(row.title) + row.texts),
            )
        }

        private fun gridItem(item: GridItem, index: Int): ScreenRow = ScreenRow(
            index = index,
            title = content.text(item.title).orEmpty(),
            texts = listOfNotNull(content.text(item.text)),
            image = content.image(item.image),
            imageSize = if (item.imageType == GridItem.IMAGE_TYPE_LARGE) RowImageSize.LARGE else RowImageSize.ICON,
            tintImage = item.imageType == GridItem.IMAGE_TYPE_ICON,
            handle = handles.add(item.onClickDelegate),
        )
    }

    /** The app's launcher icon, for `Action.APP_ICON`. */
    private fun appIcon(): AppImage? {
        if (!appIconLoaded) {
            appIconLoaded = true
            appIcon = try {
                AppImage(context.packageManager.getApplicationIcon(appPackage), tint = null)
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }
        return appIcon
    }
}
