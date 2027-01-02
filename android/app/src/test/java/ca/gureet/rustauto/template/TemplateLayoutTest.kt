package ca.gureet.rustauto.template

import android.graphics.drawable.ColorDrawable
import ca.gureet.rustauto.carhost.CarApps
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.overlay.AppImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemplateLayoutTest {
    private val measure = TextMeasure { text, size -> text.length * size * 0.55f }

    /** The map beside a 76 px rail on an 800x480 screen at 160 dpi (full screen). */
    private val fullMap = PixelRect(76, 0, 724, 480)

    /** The map in split screen on the same screen, between the rail and the player. */
    private val splitMap = PixelRect(76, 0, 455, 480)

    private fun custom(handle: Int, title: String? = null, icon: Boolean = true) =
        ScreenAction(ActionKind.CUSTOM, handle, title = title, icon = if (icon) image else null)

    // The layout only checks whether there's an image, never draws it.
    private val image = AppImage(ColorDrawable(), null)

    /** Vela's landing screen: Search (titled), list, Saved, Settings; re-centre and zoom on the map. */
    private val landing = CarScreen(
        template = "NavigationTemplate",
        id = "landing",
        kind = ScreenKind.MAP,
        actions = listOf(custom(0, "Search"), custom(1), custom(2), custom(3)),
        mapActions = listOf(custom(4), custom(5), custom(6)),
    )

    private fun rows(count: Int, texts: Int = 1) = (0 until count).map { i ->
        ScreenRow(index = i, title = "Place $i", texts = List(texts) { "Line $it" }, handle = 10 + i, browsable = true)
    }

    private fun placeList(count: Int) = CarScreen(
        template = "PlaceListNavigationTemplate",
        id = "list",
        kind = ScreenKind.MAP_WITH_CARD,
        header = ScreenHeader("Gas", start = ScreenAction(ActionKind.BACK)),
        actions = listOf(custom(0, "Search"), custom(1), custom(2), custom(3)),
        mapActions = listOf(custom(4), custom(5), custom(6)),
        list = ScreenList(rows(count)),
    )

    @Test
    fun homeListPutsSearchAtTheTopOfTheCardAndTheRestInOnePill() {
        val home = placeList(3).copy(
            header = ScreenHeader("Vela Maps", start = ScreenAction(ActionKind.APP_ICON)),
            // Vela drops Search's title on a small map; its icon still says what it is.
            actions = listOf(
                ScreenAction(ActionKind.CUSTOM, 0, icon = AppImage(ColorDrawable(), null, "ic_car_search")),
                custom(2),
                custom(3),
            ),
        )
        val l = layout(home, appName = "Vela Maps")
        val card = assertNotNullAndGet(l.card)
        val search = assertNotNullAndGet(l.searchAction)
        assertEquals(0, search.action.handle)
        assertEquals("Search Vela Maps", l.searchHint)
        assertEquals(PixelRect(card.left + 8, card.top + 8, card.width - 16, 56), search.rect)
        assertNull(l.header)
        assertEquals(card.top + 72, l.content?.top)
        // Saved and Settings: one pill, touching, in the top-right corner.
        assertEquals(listOf(2, 3), l.strip.map { it.action.handle })
        assertEquals(PixelRect(fullMap.right - 12 - 112, 12, 112, 56), l.stripPill)
    }

    private fun layout(
        screen: CarScreen,
        area: PixelRect = fullMap,
        obstacles: List<PixelRect> = emptyList(),
        state: TemplateState = TemplateState(),
        toast: String? = null,
        appName: String? = null,
        endInCard: Boolean = false,
        rules: ButtonRules = ButtonRules.of(CarApps.VELA_PACKAGE),
    ) = TemplateLayout.compute(screen, area, density = 1f, scale = 1f, obstacles, state, measure, toast, appName, endInCard, rules)

    /** Vela while navigating: volume and a red End on the strip; re-centre and overview on the map. */
    private fun navigating(vararg extra: ScreenAction) = CarScreen(
        template = "NavigationTemplate",
        id = "nav",
        kind = ScreenKind.MAP,
        actions = extra.toList() + listOf(
            custom(10),
            ScreenAction(ActionKind.CUSTOM, 11, icon = image, background = 0xFFFF0000.toInt(), primary = true),
        ),
        mapActions = listOf(custom(12), custom(13)),
    )

    /** The same in newer versions: End is a plain icon too, and every icon says by its name what it is. */
    private fun driving(vararg extra: ScreenAction) = navigating().copy(
        actions = extra.toList() + listOf(named(10, "ic_car_unmute"), named(11, "ic_car_close")),
        mapActions = listOf(named(12, "ic_car_recenter"), named(13, "ic_car_overview")),
    )

    private fun named(handle: Int, name: String) =
        ScreenAction(ActionKind.CUSTOM, handle, icon = AppImage(ColorDrawable(), null, name))

    /** The turn card and its tab in the map's top-left corner, and the trip card in its bottom-left one. */
    private val turnCard = PixelRect(88, 12, 300, 152)
    private val tripCard = PixelRect(88, 400, 300, 68)
    private val navCards = listOf(turnCard, tripCard)

    /** What's in the map pill, top to bottom: the app's buttons by their handles, rustauto's by their kinds. */
    private fun pillOf(l: TemplateLayout): List<Any> =
        l.mapStrip.map { if (it.action.kind == ActionKind.CUSTOM) it.action.handle else it.action.kind }

    @Test
    fun mapButtonsAreOnePillInTheBottomRightWithRecentreAtTheBottom() {
        val l = layout(landing, rules = ButtonRules.NONE)
        val pill = assertNotNullAndGet(l.mapPill)
        assertEquals(PixelRect(fullMap.right - 12 - 56, 480 - 12 - 3 * 56, 56, 3 * 56), pill)
        // Zoom in, zoom out, then the app's first button (re-centre) nearest the corner, touching.
        assertEquals(listOf(5, 6, 4), l.mapStrip.map { it.action.handle })
        assertEquals(listOf(300, 356, 412), l.mapStrip.map { it.rect.top })
        assertTrue(l.mapStrip.all { it.rect.left == pill.left && it.rect.width == 56 })
    }

    @Test
    fun mapButtonsSitAboveACardUnderThemAndDropFromTheTop() {
        val below = PixelRect(600, 330, 190, 72)
        assertEquals(330 - 12, layout(landing, obstacles = listOf(below)).mapPill?.bottom)
        // With a card above too, 318 - 222 = 96 px: re-centre and the one over it, a little shorter.
        val two = layout(landing, obstacles = listOf(PixelRect(600, 0, 190, 210), below))
        assertEquals(listOf(6, 4), two.mapStrip.map { it.action.handle })
        assertTrue(two.mapStrip.all { it.rect.height == 48 && it.rect.width == 56 })
        // A pixel less, and there's room for re-centre alone.
        val above = PixelRect(600, 0, 190, 211)
        val l = layout(landing, obstacles = listOf(above, below))
        assertEquals(listOf(4), l.mapStrip.map { it.action.handle })
        assertEquals(PixelRect(fullMap.right - 12 - 56, 318 - 56, 56, 56), l.mapPill)
    }

    @Test
    fun whileNavigatingVolumeJoinsTheMapButtonsAndEndGoesToTheTripCard() {
        val l = layout(navigating(), obstacles = navCards, endInCard = true, rules = ButtonRules.of(CarApps.VELA_TEST_PACKAGE))
        assertTrue(l.strip.isEmpty())
        assertNull(l.stripPill)
        // Volume on top, then overview, the arrows' button, and re-centre in the corner. Nothing says
        // whether these unnamed buttons zoom, so rustauto adds no zoom of its own.
        assertEquals(listOf(10, 13, ActionKind.MOVE, 12), pillOf(l))
        assertEquals(PixelRect(fullMap.right - 12 - 56, 480 - 12 - 4 * 56, 56, 4 * 56), l.mapPill)
    }

    @Test
    fun aDriveWithoutZoomButtonsGetsRustautosOwn() {
        val l = layout(driving(), obstacles = navCards, endInCard = true)
        assertEquals(listOf(10, ActionKind.ZOOM_IN, ActionKind.ZOOM_OUT, 13, ActionKind.MOVE, 12), pillOf(l))
        assertEquals(PixelRect(fullMap.right - 12 - 56, 480 - 12 - 6 * 56, 56, 6 * 56), l.mapPill)
        assertTrue(l.strip.isEmpty())
        // The app's own zoom is enough where it has one.
        val own = driving().copy(mapActions = listOf(named(4, "ic_car_recenter"), named(5, "ic_car_zoom_in"), named(6, "ic_car_zoom_out")))
        assertEquals(listOf(10, 5, 6, ActionKind.MOVE, 4), pillOf(layout(own, obstacles = navCards, endInCard = true)))
        // An app rustauto doesn't know keeps to its own buttons.
        val unknown = layout(driving(), obstacles = navCards, rules = ButtonRules.NONE)
        assertEquals(listOf(10, 11, 13, 12), pillOf(unknown))
    }

    @Test
    fun aShortMapShrinksItsButtonsAndThenDropsTheLeastNeeded() {
        fun pill(height: Int, end: Boolean = true) =
            layout(driving(), area = PixelRect(76, 0, 724, height), obstacles = listOf(turnCard), endInCard = end)
        // Six at 48 dp need 288 dp, and 12 dp above and below.
        val six = pill(312)
        assertEquals(6, six.mapStrip.size)
        assertTrue(six.mapStrip.all { it.rect.height == 48 && it.rect.width == 56 })
        // The arrows go first: a finger can drag the map. Then volume, then overview, then the zoom, both at once.
        assertEquals(listOf(10, ActionKind.ZOOM_IN, ActionKind.ZOOM_OUT, 13, 12), pillOf(pill(311)))
        assertEquals(listOf(ActionKind.ZOOM_IN, ActionKind.ZOOM_OUT, 13, 12), pillOf(pill(24 + 4 * 48)))
        assertEquals(listOf(ActionKind.ZOOM_IN, ActionKind.ZOOM_OUT, 12), pillOf(pill(24 + 3 * 48)))
        assertEquals(listOf(12), pillOf(pill(24 + 2 * 48)))
        // End is the last to go when there's no trip card for it.
        assertEquals(listOf(11, ActionKind.ZOOM_IN, ActionKind.ZOOM_OUT, 12), pillOf(pill(24 + 4 * 48, end = false)))
        assertEquals(listOf(11), pillOf(pill(24 + 48, end = false)))
    }

    @Test
    fun theArrowsComeOutBesideTheMapButtonsAndMoveTheMap() {
        val hidden = layout(driving(), obstacles = navCards, endInCard = true)
        assertNull(hidden.panPad)
        val l = layout(driving(), obstacles = navCards, endInCard = true, state = TemplateState(panPad = true))
        val pill = assertNotNullAndGet(l.mapPill)
        assertEquals(hidden.mapPill, pill)
        val pad = assertNotNullAndGet(l.panPad)
        assertEquals(PixelRect(pill.left - 12 - 168, pill.bottom - 168, 168, 168), pad.rect)
        for (arrow in pad.arrows) {
            val (x, y) = arrow.rect.left + 28 to arrow.rect.top + 28
            assertEquals(TemplateTarget.Pan(arrow.direction), l.hitTest(x, y))
            assertEquals(pad.rect.left + 84 + arrow.direction.dx * 56, x)
            assertEquals(pad.rect.top + 84 + arrow.direction.dy * 56, y)
        }
        // Between the arrows is the card's, not the map's.
        assertEquals(TemplateTarget.Surface, l.hitTest(pad.rect.left + 84, pad.rect.top + 84))
        assertNull(l.hitTest(pad.rect.left - 20, pad.rect.top + 84))
    }

    @Test
    fun theArrowsKeepClearOfTheCardsOrAreNotOffered() {
        // Split screen: the trip card reaches under them, so they stand on it.
        val trip = PixelRect(88, 410, 238, 58)
        val l = layout(driving(), area = splitMap, obstacles = listOf(PixelRect(88, 12, 238, 129), trip), endInCard = true, state = TemplateState(panPad = true))
        val pad = assertNotNullAndGet(l.panPad)
        assertEquals(trip.top - 12, pad.rect.bottom)
        // With no room between the cards either, there's no button for them.
        val tall = layout(
            driving(),
            area = splitMap,
            obstacles = listOf(PixelRect(88, 12, 300, 260), trip),
            endInCard = true,
            state = TemplateState(panPad = true),
        )
        assertNull(tall.panPad)
        assertFalse(ActionKind.MOVE in pillOf(tall))
    }

    @Test
    fun aToastGoesAboveTheTripCard() {
        val trip = PixelRect(88, 400, 300, 68)
        val clear = assertNotNullAndGet(layout(driving(), toast = "Route updated").toast)
        val lifted = assertNotNullAndGet(layout(driving(), obstacles = listOf(trip), toast = "Route updated").toast)
        assertEquals(480 - 24, clear.bottom)
        assertEquals(trip.top - 12, lifted.bottom)
        assertEquals(clear.left, lifted.left)
    }

    @Test
    fun whileNavigatingEndStaysOnTheMapWithoutTheTripCardAndTitlesStayInTheCorner() {
        val l = layout(navigating(custom(9, "Faster -3 min", icon = false)), obstacles = listOf(turnCard))
        assertEquals(listOf(9, 11), l.strip.map { it.action.handle })
        assertTrue(l.strip.all { it.rect.top == 12 })
        assertEquals(listOf(10, 13, ActionKind.MOVE, 12), pillOf(l))
    }


    @Test
    fun landingGetsASearchCardInTheTopLeft() {
        val l = layout(landing, appName = "Vela Maps")
        val card = assertNotNullAndGet(l.actionCard)
        // 12 dp from the map's edges, 300 dp wide: padding, the search box, then the chips.
        assertEquals(PixelRect(88, 12, 300, 8 + 56 + 8 + 48 + 8), card)
        val search = assertNotNullAndGet(l.searchAction)
        assertEquals(0, search.action.handle)
        assertEquals(PixelRect(96, 20, 284, 56), search.rect)
        assertEquals("Search Vela Maps", l.searchHint)
        // Vela's other three actions are icons, so round chips in a row under the box.
        assertEquals(listOf(1, 2, 3), l.strip.map { it.action.handle })
        assertEquals(listOf(96, 152, 208), l.strip.map { it.rect.left })
        assertTrue(l.strip.all { it.rect.top == 84 && it.rect.width == 48 && it.rect.height == 48 && !it.showTitle })
        // It covers the map like a card, and its parts take taps.
        assertEquals(card, l.covered)
        assertEquals(TemplateTarget.Button(search.action), l.hitTest(search.rect.left + 30, search.rect.top + 10))
        assertEquals(TemplateTarget.Surface, l.hitTest(card.right - 10, card.bottom - 10))
        assertNull(l.card)
        assertNull(l.panel)
    }

    @Test
    fun anAppWithoutRulesGetsOrdinaryButtons() {
        val none = ButtonRules.of("com.example.maps")
        // Search is a chip like the others.
        val idle = layout(landing, appName = "Example", rules = none)
        assertNull(idle.searchAction)
        assertNull(idle.searchHint)
        assertEquals(listOf(0, 1, 2, 3), idle.strip.map { it.action.handle })
        // On a home list the title stays, and Search is in the strip.
        val home = placeList(3).copy(header = ScreenHeader("Example", start = ScreenAction(ActionKind.APP_ICON)))
        val list = layout(home, rules = none)
        assertNull(list.searchAction)
        assertNotNull(list.header)
        assertTrue(list.strip.any { it.action.handle == 0 })
        // A coloured main button stays on the map: nothing says it ends the drive.
        val driving = layout(navigating(), obstacles = listOf(turnCard), endInCard = true, rules = none)
        assertEquals(listOf(11), driving.strip.map { it.action.handle })
        assertFalse(none.isEnd(driving.strip.single().action))
    }

    @Test
    fun searchCardChipsShowTheirTitlesWhenTheyFit() {
        val screen = landing.copy(actions = listOf(custom(0, "Search"), custom(1, "Saved"), custom(2, "Settings")))
        val l = layout(screen)
        // Without the app's name, the box says what the action says.
        assertEquals("Search", l.searchHint)
        assertTrue(l.strip.all { it.showTitle })
        assertTrue(l.strip.all { it.rect.right <= l.actionCard!!.right - 8 })
        // Without a search action, every action is a chip.
        val noSearch = layout(landing.copy(actions = listOf(custom(1, "Saved"), custom(2))))
        assertNull(noSearch.searchAction)
        assertEquals(2, noSearch.strip.size)
        assertEquals(PixelRect(88, 12, 300, 8 + 48 + 8), noSearch.actionCard)
    }

    @Test
    fun placeListGetsACardOnTheLeftAndStripsBesideIt() {
        val l = layout(placeList(6))
        val card = assertNotNullAndGet(l.card)
        assertEquals(88, card.left)
        assertEquals(12, card.top)
        // 42% of 724 px, between 250 and 400 dp.
        assertEquals(304, card.width)
        // As tall as its header and six rows of 66 px.
        assertEquals(12 + 56 + 6 * 66, card.bottom)
        assertEquals(card, l.covered)
        val header = assertNotNullAndGet(l.header)
        assertEquals(56, header.rect.height)
        assertEquals(ActionKind.BACK, header.start?.action?.kind)
        assertTrue(l.strip.all { it.rect.left >= card.right + 12 })
        assertNull(l.actionCard)
        assertEquals(6, l.rows.size)
        assertTrue(l.rows.all { it.rect.left == card.left && it.rect.width == card.width })
    }

    @Test
    fun routeChoicesAreTheirTimeAndOneLine() {
        val routes = (0 until 3).map { i ->
            ScreenRow(
                index = i,
                title = "Route $i",
                texts = listOf("${20 + i} min · 12 mi", "Tolls"),
                route = RouteInfo("${20 + i} min", "12 mi", listOf("Route $i", "Tolls")),
            )
        }
        val screen = CarScreen(
            template = "RoutePreviewNavigationTemplate",
            id = "preview",
            kind = ScreenKind.MAP_WITH_CARD,
            header = ScreenHeader("Coffee", start = ScreenAction(ActionKind.BACK)),
            list = ScreenList(routes, selectable = true, selectHandle = 7),
            buttons = listOf(ScreenAction(ActionKind.CUSTOM, 9, title = "Go", primary = true, navigate = true)),
        )
        val l = layout(screen)
        // All three routes show, each 66 px whatever the number of texts.
        assertEquals(3, l.rows.size)
        assertTrue(l.rows.all { it.rect.height == 66 && it.tappable })
        assertEquals(0, l.maxScroll)
        // The same rows outside a route list keep both lines.
        val plain = layout(screen.copy(list = ScreenList(routes)))
        assertEquals(86, plain.rows.first().rect.height)
    }

    @Test
    fun cardIsOnlyAsTallAsItsRows() {
        val l = layout(placeList(2))
        assertEquals(12 + 56 + 2 * 66, l.card?.bottom)
        assertEquals(0, l.maxScroll)
    }

    @Test
    fun splitScreenGetsASmallerCard() {
        val l = layout(placeList(6), area = splitMap)
        val card = assertNotNullAndGet(l.card)
        // 455 px of map is under 640 dp, so the card's contents are drawn at 85%.
        assertEquals(0.85f, l.contentScale, 0.001f)
        // 42% of 455 px is under the 250 dp minimum, which is 213 px at 85%: under half the map.
        assertEquals(213, card.width)
        assertTrue(card.width < splitMap.width / 2)
        // Header 48 px and six rows of 57 px: the map keeps its bottom 82 px too.
        assertEquals(48, l.header?.rect?.height)
        assertEquals(57, l.rows.first().rect.height)
        assertEquals(12 + 48 + 6 * 57, card.bottom)
        // The strips beside it stay full size.
        assertTrue(l.strip.all { it.rect.height == 56 && it.rect.left >= card.right + 12 })
        assertTrue(l.mapStrip.all { it.rect.height == 56 })
    }

    @Test
    fun fullScreenTemplatesKeepTheirSizeInSplitScreen() {
        val list = placeList(3).copy(kind = ScreenKind.FULL)
        assertEquals(1f, layout(list, area = splitMap).contentScale, 0f)
    }

    @Test
    fun loadingCardLeavesRoomForTheSpinner() {
        val l = layout(placeList(0).copy(loading = true))
        assertEquals(12 + 56 + 120, l.card?.bottom)
    }

    @Test
    fun cardStopsAboveAMiniPlayerOnItsSide() {
        val mini = PixelRect(84, 400, 336, 72)
        val l = layout(placeList(10), obstacles = listOf(mini))
        assertEquals(mini.top - 12, l.card?.bottom)
        assertTrue(l.maxScroll > 0)
    }

    @Test
    fun longListScrollsAndClampsTheOffset() {
        val l = layout(placeList(10), state = TemplateState(scroll = 10_000))
        assertTrue(l.maxScroll > 0)
        assertEquals(l.maxScroll, l.scroll)
        val content = assertNotNullAndGet(l.content)
        assertEquals(content.bottom, l.rows.last().rect.bottom)
        assertTrue(l.scrollsAt(content.left + 10, content.top + 10))
        val range = assertNotNullAndGet(l.visibleRange())
        assertEquals(10, range.second)
        assertTrue(range.first > 0)
    }

    @Test
    fun shortListDoesNotScroll() {
        val l = layout(placeList(3), state = TemplateState(scroll = 50))
        assertEquals(0, l.maxScroll)
        assertEquals(0, l.scroll)
        assertEquals(0 to 3, l.visibleRange())
    }

    @Test
    fun hitTestFindsButtonsRowsAndTheCard() {
        val l = layout(placeList(3))
        val search = l.strip.first()
        assertEquals(TemplateTarget.Button(search.action), l.hitTest(search.rect.left + 5, search.rect.top + 5))
        val row = l.rows[1]
        assertEquals(TemplateTarget.Row(row.row), l.hitTest(row.rect.left + 20, row.rect.top + 10))
        // The card's header swallows touches; the map beside and below the card doesn't.
        val card = l.card!!
        assertEquals(TemplateTarget.Surface, l.hitTest(card.left + 120, card.top + 20))
        assertNull(l.hitTest(card.right + 60, 240))
        assertNull(l.hitTest(card.left + 10, card.bottom + 10))
        // A little slop around map buttons.
        val zoom = l.mapStrip.first().rect
        assertEquals(TemplateTarget.Button(l.mapStrip.first().action), l.hitTest(zoom.left - 4, zoom.top + 10))
    }

    @Test
    fun rowWithoutAListenerIsNotTappable() {
        val screen = placeList(1).copy(list = ScreenList(listOf(ScreenRow(index = 0, title = "Results from open map data"))))
        val l = layout(screen)
        val row = l.rows.single()
        assertFalse(row.tappable)
        assertEquals(TemplateTarget.Surface, l.hitTest(row.rect.left + 5, row.rect.top + 5))
    }

    @Test
    fun routePreviewPutsItsNavigateButtonAtTheBottomOfTheCard() {
        val go = ScreenAction(ActionKind.CUSTOM, 9, title = "Go", primary = true)
        val screen = CarScreen(
            template = "RoutePreviewNavigationTemplate",
            id = "preview",
            kind = ScreenKind.MAP_WITH_CARD,
            header = ScreenHeader("Coffee", start = ScreenAction(ActionKind.BACK)),
            list = ScreenList(rows(3, texts = 1), selectable = true, selected = 0, selectHandle = 7),
            buttons = listOf(go),
        )
        val l = layout(screen, state = TemplateState(selected = 2))
        val button = l.buttons.single()
        val card = l.card!!
        assertEquals(card.bottom - 12, button.rect.bottom)
        assertTrue(l.content!!.bottom <= button.rect.top)
        assertEquals(2, l.selected)
    }

    @Test
    fun settingsListIsACardBesideTheMap() {
        val screen = CarScreen(
            template = "ListTemplate",
            id = "settings",
            kind = ScreenKind.FULL,
            header = ScreenHeader("Settings", start = ScreenAction(ActionKind.BACK)),
            list = ScreenList(rows(6, texts = 0)),
        )
        val l = layout(screen)
        // Settings is a card on the map's left, not a panel over all of it, and the map centres beside it.
        assertNull(l.panel)
        val card = assertNotNullAndGet(l.card)
        assertEquals(88, card.left)
        assertEquals(12, card.top)
        assertEquals(card, l.covered)
        val header = l.header!!
        assertNotNull(header.title)
        assertEquals(TemplateTarget.Button(ScreenAction(ActionKind.BACK)), l.hitTest(header.start!!.rect.left + 5, header.rect.top + 5))
    }

    @Test
    fun compactListActionsSitBesideTheCard() {
        val screen = CarScreen(
            template = "ListTemplate",
            id = "saved",
            kind = ScreenKind.FULL,
            header = ScreenHeader("Saved", start = ScreenAction(ActionKind.BACK)),
            actions = listOf(custom(1, "Edit", icon = false)),
            list = ScreenList(rows(2)),
        )
        val l = layout(screen)
        // A list without search is a card beside the map; its actions sit beside it.
        assertNotNull(l.card)
        assertEquals("Edit", l.strip.single().action.title)
        assertEquals(12, l.strip.single().rect.top)
    }

    @Test
    fun searchShowsABoxAndTheKeyboard() {
        val screen = CarScreen(
            template = "SearchTemplate",
            id = "search",
            kind = ScreenKind.FULL,
            header = ScreenHeader(null, start = ScreenAction(ActionKind.BACK)),
            search = ScreenSearch(handle = 3, hint = "Search"),
            list = ScreenList(rows(3)),
        )
        val closed = layout(screen)
        assertNotNull(closed.searchBox)
        assertNull(closed.keyboard)
        assertEquals(TemplateTarget.SearchBox, closed.hitTest(closed.searchBox!!.left + 20, closed.searchBox!!.top + 10))

        val open = layout(screen, state = TemplateState(keyboard = true))
        val kb = open.keyboard!!
        // Inside the panel card, 12 dp from its edges.
        assertEquals(480 - 12 - 12, kb.bottom)
        assertEquals(open.panel!!.left + 12, kb.left)
        assertTrue(kb.height <= (480 * Keyboard.MAX_HEIGHT_FRACTION).toInt() + 1)
        assertEquals(open.content!!.bottom, kb.top)
        val q = open.keys.first { it.key == Key.Text("q") }
        assertEquals(TemplateTarget.KeyTarget(Key.Text("q")), open.hitTest(q.rect.left + 2, q.rect.top + 2))
    }

    @Test
    fun toastSitsAboveTheKeyboardOrTheBottom() {
        val l = layout(landing, toast = "Parking saved")
        val toast = l.toast!!
        assertEquals(480 - 24, toast.bottom)
        assertEquals(fullMap.left + fullMap.width / 2, toast.left + toast.width / 2, 1f)
        assertNull(layout(landing, toast = " ").toast)
    }

    @Test
    fun widerScreensScaleEverything() {
        val big = TemplateLayout.compute(
            placeList(3), PixelRect(114, 0, 1806, 720), density = 1.5f, scale = 1.26f,
            obstacles = emptyList(), state = TemplateState(), measure = measure,
        )
        val header = big.header!!
        // A big map isn't compact, whatever the UI scale.
        assertEquals(1.26f, big.contentScale, 0.001f)
        assertEquals((56 * 1.5f * 1.26f).toInt(), header.rect.height, 1f)
        // 42% of 1806 = 758, capped at 400 dp.
        assertEquals((400 * 1.5f * 1.26f).toInt(), big.card!!.width, 1f)
    }

    private fun assertEquals(expected: Int, actual: Int, delta: Float) =
        org.junit.Assert.assertEquals(expected.toFloat(), actual.toFloat(), delta)

    private fun <T> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
