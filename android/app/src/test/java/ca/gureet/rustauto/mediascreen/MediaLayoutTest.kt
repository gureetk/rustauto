package ca.gureet.rustauto.mediascreen

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.media.PlaybackPosition
import ca.gureet.rustauto.template.Key
import ca.gureet.rustauto.template.TextMeasure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class MediaLayoutTest {
    /** Text half as wide as it is tall per character, near enough to Roboto for layout tests. */
    private val measure = TextMeasure { text, size -> text.length * size * 0.5f }

    /** The DHU's 800x480 at 160 dpi, beside the 76 dp rail. */
    private val dhu = PixelRect(76, 0, 724, 480)

    private val app = MediaAppEntry("com.example.music", "Music", ArtKey("app"))
    private val other = MediaAppEntry("com.example.podcasts", "Podcasts", null)

    private fun item(id: String, style: ItemStyle = ItemStyle.LIST, group: String? = null, browsable: Boolean = false) =
        BrowseItem(id, "Item $id", "Subtitle", browsable = browsable, playable = !browsable, art = ArtKey(id), style = style, group = group)

    private fun tabs(vararg titles: String) = titles.mapIndexed { i, t -> MediaTab("tab$i", t, null, ContentStyle.DEFAULT) }

    private fun playback(
        canPrevious: Boolean = true,
        canNext: Boolean = true,
        custom: List<CustomControl> = emptyList(),
        playing: Boolean = true,
    ) = PlaybackInfo(
        title = "Song",
        subtitle = "Artist",
        album = "Album",
        art = ArtKey("art"),
        position = PlaybackPosition(30_000, 0, 1f, playing, 180_000),
        canPrevious = canPrevious,
        canNext = canNext,
        canSeek = true,
        custom = custom,
        mediaId = "3",
    )

    private fun model(
        view: MediaView = MediaView.BROWSE,
        items: List<BrowseItem> = (1..20).map { item("$it") },
        tabs: List<MediaTab> = emptyList(),
        connection: Connection = Connection.CONNECTED,
        apps: List<MediaAppEntry> = listOf(app, other),
        playback: PlaybackInfo? = null,
        scroll: Int = 0,
        path: List<Crumb> = emptyList(),
    ) = MediaModel(
        view = view,
        apps = apps,
        app = app,
        connection = connection,
        tabs = tabs,
        path = path,
        content = NodeContent.Loaded(items),
        searchSupported = true,
        playback = playback,
        scroll = scroll,
    )

    private fun layout(m: MediaModel, area: PixelRect = dhu, density: Float = 1f, scale: Float = 1f) =
        MediaLayout.compute(m, area, density, scale, measure)

    private fun centre(r: PixelRect) = (r.left + r.width / 2) to (r.top + r.height / 2)

    private fun inside(outer: PixelRect, inner: PixelRect) =
        inner.left >= outer.left && inner.top >= outer.top && inner.right <= outer.right && inner.bottom <= outer.bottom

    @Test
    fun contentStyleHintsApplyFromTheRootDownAndPerItem() {
        assertEquals(ItemStyle.LIST, ItemStyle.fromHint(1))
        assertEquals(ItemStyle.GRID, ItemStyle.fromHint(2))
        assertEquals(ItemStyle.CATEGORY_LIST, ItemStyle.fromHint(3))
        assertEquals(ItemStyle.CATEGORY_GRID, ItemStyle.fromHint(4))
        assertNull(ItemStyle.fromHint(0))
        assertNull(ItemStyle.fromHint(7))

        // Root extras: folders as a grid, songs as a list.
        val root = ContentStyle.DEFAULT.overriddenBy(browsableHint = 2, playableHint = 0)
        assertEquals(ContentStyle(ItemStyle.GRID, ItemStyle.LIST), root)
        // A folder's own hints apply to its children; 0 keeps the parent's.
        val folder = root.overriddenBy(browsableHint = 0, playableHint = 2)
        assertEquals(ContentStyle(ItemStyle.GRID, ItemStyle.GRID), folder)
        assertEquals(ItemStyle.GRID, root.forItem(browsable = true, single = null))
        assertEquals(ItemStyle.LIST, root.forItem(browsable = false, single = null))
        // A single item's own hint wins.
        assertEquals(ItemStyle.CATEGORY_LIST, root.forItem(browsable = true, single = ItemStyle.CATEGORY_LIST))
    }

    @Test
    fun headerHasTheAppAndButtonsAndListRowsFillTheRest() {
        val l = layout(model(playback = playback()))
        assertEquals(PixelRect(76, 0, 724, 64), l.header)
        assertNotNull(l.chip)
        // Several apps, so the app's name switches apps.
        assertTrue(l.headerButtons.any { it.target == MediaTarget.Apps })
        // Search and Now Playing at the end, Now Playing rightmost.
        val ends = l.headerButtons.filter { it.target == MediaTarget.Search || it.target == MediaTarget.NowPlaying }
        assertEquals(2, ends.size)
        val search = ends.first { it.target == MediaTarget.Search }.rect
        val nowPlaying = ends.first { it.target == MediaTarget.NowPlaying }.rect
        assertTrue(search.right <= nowPlaying.left)
        assertEquals(800 - 8, nowPlaying.right)
        assertTrue(l.headerButtons.none { it.target == MediaTarget.Back })

        val content = l.content!!
        assertEquals(64, content.top)
        assertEquals(480, content.bottom)
        val rows = l.cells.filter { it.kind == CellKind.ROW }
        // Rows of 72 px from 8 px below the header; only those on screen are kept.
        assertEquals(72, rows.first().rect.height)
        assertEquals(64 + 8, rows.first().rect.top)
        assertTrue(rows.size in 5..7)
        assertTrue(rows.all { it.rect.bottom > content.top && it.rect.top < content.bottom })
        // 20 rows of 72 plus padding, less the 416 px on screen.
        assertEquals(8 + 20 * 72 + 16 - 416, l.maxScroll)
        // The playing item is marked.
        assertTrue(l.cells.first { it.item?.id == "3" }.current)
        assertFalse(l.cells.first { it.item?.id == "2" }.current)
    }

    @Test
    fun theAppSwitcherSaysItIsLookingUntilTheAppsAreRead() {
        val none = MediaModel(view = MediaView.APPS)
        assertEquals("Looking for media apps…", layout(none.copy(appsLoading = true)).message?.title)
        assertEquals("No media apps found", layout(none).message?.title)
        assertNull(layout(none.copy(apps = listOf(app), appsLoading = true)).message)
    }

    @Test
    fun oneAppHasNoSwitcherAndNothingPlayingHasNoNowPlayingButton() {
        val l = layout(model(apps = listOf(app)))
        assertNotNull(l.chip)
        assertTrue(l.headerButtons.none { it.target == MediaTarget.Apps || it.target == MediaTarget.NowPlaying })
    }

    @Test
    fun aScrolledListIsTheWholeListCutToTheScreen() {
        // Rows, category rows and both kinds of tile, in groups of 7.
        val styles = listOf(ItemStyle.LIST, ItemStyle.GRID, ItemStyle.CATEGORY_LIST, ItemStyle.CATEGORY_GRID)
        val items = (0 until 70).map { i -> item("$i", styles[i / 5 % 4], group = "Group ${i / 7}") }
        val entries = (0 until 70).map { QueueEntry(it.toLong(), "Song $it", "", null) }
        val models = listOf(
            model(items = items, playback = playback()),
            model(view = MediaView.QUEUE, playback = playback()).copy(queue = entries),
            model(view = MediaView.APPS, apps = (0 until 70).map { MediaAppEntry("app$it", "App $it", null) }),
        )
        for (m in models) {
            // Tall enough to show everything at once.
            val whole = layout(m, area = dhu.copy(height = 100_000))
            assertEquals(0, whole.maxScroll)
            val top = layout(m)
            assertTrue(top.maxScroll > 0)
            for (scroll in (0..top.maxScroll step 37) + top.maxScroll) {
                val l = layout(m.copy(scroll = scroll))
                val content = l.content!!
                val expected = whole.cells
                    .map { it.copy(rect = it.rect.copy(top = it.rect.top - scroll)) }
                    .filter { it.rect.bottom > content.top && it.rect.top < content.bottom }
                assertEquals("${m.view} at $scroll", expected, l.cells)
                assertEquals(scroll, l.scroll)
            }
            // Past either end: the same as at the end.
            assertEquals(layout(m.copy(scroll = top.maxScroll)), layout(m.copy(scroll = 1_000_000)))
            assertEquals(top, layout(m.copy(scroll = -1)))
        }
    }

    @Test
    fun scrollingIsClampedAndMovesTheRows() {
        val top = layout(model(scroll = -50))
        assertEquals(0, top.scroll)
        val bottom = layout(model(scroll = 100_000))
        assertEquals(bottom.maxScroll, bottom.scroll)
        assertEquals("20", bottom.cells.last { it.kind == CellKind.ROW }.item?.id)
        val some = layout(model(scroll = 72))
        assertEquals(64 + 8 - 72, some.cells.first().rect.top)
        assertEquals("1", some.cells.first().item?.id)
    }

    @Test
    fun shortTabsGoInTheHeaderAndLongOnesGetTheirOwnRow() {
        val short = layout(model(tabs = tabs("Home", "Library", "Radio")))
        assertNull(short.tabRow)
        assertEquals(3, short.tabs.size)
        assertTrue(short.tabs.all { inside(short.header, it.rect) })
        // Between the app's name and the end buttons, left to right.
        assertTrue(short.tabs.first().rect.left > short.chip!!.right)
        assertTrue(short.tabs.zipWithNext().all { (a, b) -> a.rect.right <= b.rect.left })
        assertEquals(64, short.content!!.top)

        val long = layout(model(tabs = tabs("Recently played", "Your library", "Podcasts and shows", "Downloads")))
        val row = long.tabRow!!
        assertEquals(64, row.top)
        assertEquals(4, long.tabs.size)
        assertTrue(long.tabs.all { inside(row, it.rect) })
        assertEquals(row.bottom, long.content!!.top)

        // Tabs only at the top level of the browse view.
        val deeper = layout(model(tabs = tabs("Home", "Library"), path = listOf(Crumb("a", "Albums", ContentStyle.DEFAULT))))
        assertTrue(deeper.tabs.isEmpty())
        assertEquals("Albums", deeper.titleText)
        assertTrue(deeper.headerButtons.any { it.target == MediaTarget.Back })
        assertNull(deeper.chip)
    }

    @Test
    fun gridItemsAreLaidOutInColumnsUnderTheirGroupHeadings() {
        assertEquals(4, MediaLayout.columns(692, 132, 12))
        assertEquals(1, MediaLayout.columns(50, 132, 12))
        val items = (1..6).map { item("g$it", ItemStyle.GRID, group = "Albums") } +
            (1..3).map { item("l$it", ItemStyle.LIST, group = "Songs") }
        val l = layout(model(items = items))
        assertEquals("Albums", l.cells.first().title)
        assertEquals(CellKind.GROUP, l.cells.first().kind)
        val tiles = l.cells.filter { it.kind == CellKind.TILE }
        // Four columns of 164 px (692 px less three 12 px gaps), art square plus two lines.
        assertEquals(164, tiles.first().rect.width)
        assertEquals(164 + 52, tiles.first().rect.height)
        val firstRow = tiles.filter { it.rect.top == tiles.first().rect.top }
        assertEquals(4, firstRow.size)
        assertTrue(tiles.any { it.rect.top > tiles.first().rect.top })
        // Rows after the grid, under their own heading.
        val all = layout(model(items = items, scroll = 10_000))
        assertTrue(all.cells.any { it.kind == CellKind.GROUP && it.title == "Songs" })
        assertTrue(all.cells.any { it.kind == CellKind.ROW && it.item?.id == "l3" })
    }

    @Test
    fun tapsFindRowsTabsAndHeaderButtons() {
        val m = model(tabs = tabs("Home", "Library"), playback = playback())
        val l = layout(m)
        val row = l.cells.first { it.kind == CellKind.ROW }
        val (rx, ry) = centre(row.rect)
        assertEquals(MediaTarget.Item(row.item!!), l.hitTest(rx, ry))
        val tab = l.tabs[1]
        val (tx, ty) = centre(tab.rect)
        assertEquals(MediaTarget.Tab(1), l.hitTest(tx, ty))
        val (cx, cy) = centre(l.chip!!)
        assertEquals(MediaTarget.Apps, l.hitTest(cx, cy))
        // The rail isn't the media screen's.
        assertNull(l.hitTest(40, 200))
        // Empty parts of the screen are still the media screen's.
        assertEquals(MediaTarget.Surface, l.hitTest(dhu.left + 2, dhu.bottom - 2))
        assertTrue(l.scrollsAt(rx, ry))
        assertFalse(l.scrollsAt(cx, cy))
    }

    @Test
    fun nowPlayingPutsArtBesideTheTextOnAWideScreen() {
        val l = layout(model(view = MediaView.PLAYBACK, playback = playback()))
        assertNull(l.message)
        val p = l.playback!!
        val art = p.art!!
        assertEquals(art.width, art.height)
        assertTrue(art.right < p.title.left)
        assertTrue(p.title.bottom <= p.subtitle.top)
        assertTrue(p.subtitle.bottom <= p.album!!.top)
        assertTrue(p.album!!.bottom < p.progress.top)
        assertTrue(p.progress.bottom < p.controls.first().rect.top)
        assertEquals(
            listOf(MediaTarget.Previous, MediaTarget.PlayPause, MediaTarget.Next),
            p.controls.map { it.target },
        )
        // Browse at the end of the header; no queue button without a queue.
        assertTrue(l.headerButtons.any { it.target == MediaTarget.Browse })
        assertTrue(l.headerButtons.none { it.target == MediaTarget.Queue })
        assertTrue(p.controls.all { inside(dhu, it.rect) })

        // Seeking: the middle of the bar is half way.
        val bar = p.progress
        assertEquals(0.5f, l.seekFraction(bar.left + bar.width / 2)!!, 0.01f)
        assertEquals(MediaTarget.Seek, l.hitTest(bar.left + 10, bar.top + 2))
        val (px, py) = centre(p.controls[1].rect)
        assertEquals(MediaTarget.PlayPause, l.hitTest(px, py))
    }

    @Test
    fun nowPlayingStacksArtAboveTheTextOnAPortraitScreen() {
        // A tall portrait screen at 240 dpi, above its rail: big art on top.
        val tall = PixelRect(0, 0, 720, 1100)
        val l = layout(model(view = MediaView.PLAYBACK, playback = playback()), area = tall, density = 1.5f)
        val p = l.playback!!
        val art = p.art!!
        assertTrue(art.bottom <= p.title.top)
        assertEquals((MediaLayout.ART_MAX_DP * 1.5f).roundToInt(), art.width)
        assertTrue(p.controls.all { inside(tall, it.rect) })

        // A near-square one (800x760 less its rail) still fits smaller art above the text.
        val square = PixelRect(0, 0, 800, 652)
        val s = layout(model(view = MediaView.PLAYBACK, playback = playback()), area = square, density = 1.5f).playback!!
        assertTrue(s.art!!.width >= (MediaLayout.STACKED_ART_MIN_DP * 1.5f).roundToInt())
        assertTrue(s.art!!.bottom <= s.title.top)
        assertTrue(s.controls.all { inside(square, it.rect) })
    }

    @Test
    fun customActionsTakeEmptySkipSlotsThenTheEnds() {
        val custom = (1..4).map { CustomControl("c$it", "Action $it", null) }
        val l = layout(model(view = MediaView.PLAYBACK, playback = playback(canPrevious = false, custom = custom)))
        val targets = l.playback!!.controls.map { it.target }
        assertEquals(
            listOf(
                MediaTarget.Custom("c2"),
                MediaTarget.Custom("c1"),
                MediaTarget.PlayPause,
                MediaTarget.Next,
                MediaTarget.Custom("c3"),
            ),
            targets,
        )
        // Left to right without overlapping.
        val rects = l.playback!!.controls.map { it.rect }
        assertTrue(rects.zipWithNext().all { (a, b) -> a.right <= b.left })
    }

    @Test
    fun messagesExplainRefusalsAndLoading() {
        val refused = layout(model(connection = Connection.REFUSED))
        assertEquals(MessageAction.OTHER_APP, refused.message!!.action)
        assertTrue(refused.message!!.title.contains("Music"))
        assertNotNull(refused.messageButton)
        assertNull(refused.content)
        val (bx, by) = centre(refused.messageButton!!)
        assertEquals(MediaTarget.Action, refused.hitTest(bx, by))

        val alone = layout(model(connection = Connection.REFUSED, apps = listOf(app)))
        assertEquals(MessageAction.START_APP, alone.message!!.action)

        val empty = layout(model(connection = Connection.EMPTY))
        assertNotNull(empty.message)

        val connecting = layout(model(connection = Connection.CONNECTING))
        assertNull(connecting.message!!.action)

        val failed = layout(model(connection = Connection.FAILED))
        assertEquals(MessageAction.RETRY, failed.message!!.action)

        val loading = layout(model().copy(content = NodeContent.Loading))
        assertEquals("Loading…", loading.message!!.title)

        val nothing = layout(model(items = emptyList()))
        assertEquals("Nothing here", nothing.message!!.title)

        // A refused app that's playing still shows Now Playing.
        val playing = layout(model(view = MediaView.PLAYBACK, connection = Connection.REFUSED, playback = playback()))
        assertNull(playing.message)
        assertNotNull(playing.playback)

        val error = layout(model(view = MediaView.PLAYBACK, playback = playback().copy(error = "Sign in to play", errorAction = "Sign in")))
        assertEquals("Sign in to play", error.message!!.title)
        assertEquals(MessageAction.FIX_ERROR, error.message!!.action)
    }

    @Test
    fun searchOpensTheKeyboardUnderTheResults() {
        val m = model(view = MediaView.SEARCH).copy(keyboard = true, searchResults = NodeContent.Loaded((1..3).map { item("s$it") }))
        val l = layout(m)
        assertNotNull(l.searchBox)
        assertTrue(l.headerButtons.any { it.target == MediaTarget.Back })
        val board = l.keyboard!!
        // 12 dp inside the card's edges.
        assertEquals(480 - 12, board.bottom)
        assertEquals(l.area.left + 12, board.left)
        assertTrue(l.keys.isNotEmpty())
        assertEquals(board.top, l.content!!.bottom)
        val key = l.keys.first { it.key == Key.Text("a") }
        val (kx, ky) = centre(key.rect)
        assertEquals(MediaTarget.KeyTarget(Key.Text("a")), l.hitTest(kx, ky))

        val closed = layout(m.copy(keyboard = false, searchResults = null))
        assertNull(closed.keyboard)
        assertEquals("Search Music", closed.message!!.title)
    }

    @Test
    fun queueAndAppsViews() {
        val queue = (1..30).map { QueueEntry(it.toLong(), "Track $it", "Artist", null) }
        val m = model(view = MediaView.QUEUE, playback = playback().copy(activeQueueId = 12)).copy(queue = queue)
        val l = layout(m)
        assertEquals("Up next", l.titleText)
        assertTrue(l.cells.all { it.kind == CellKind.QUEUE_ROW })
        assertTrue(l.queueScrollTo(11) > 0)
        val scrolled = layout(m.copy(scroll = l.queueScrollTo(11)))
        assertTrue(scrolled.cells.first { it.current }.target == MediaTarget.QueueItem(12))

        val apps = layout(model(view = MediaView.APPS))
        assertEquals("Media apps", apps.titleText)
        val tiles = apps.cells.filter { it.kind == CellKind.APP_TILE }
        assertEquals(2, tiles.size)
        assertTrue(tiles.first { it.target == MediaTarget.App("com.example.music") }.current)
    }

    @Test
    fun bigScreensScaleUpAndTinyOnesDoNotCrash() {
        // 1920x720 at 240 dpi, UI scale 1.26, beside a 114 px rail.
        val big = layout(model(playback = playback()), area = PixelRect(114, 0, 1806, 720), density = 1.5f, scale = 1.26f)
        assertEquals((64 * 1.5f * 1.26f).roundToInt(), big.header.height)
        val row = big.cells.first { it.kind == CellKind.ROW }
        // Lists don't stretch across a very wide screen.
        assertTrue(row.rect.width <= (MediaLayout.LIST_MAX_DP * 1.5f * 1.26f).toInt() + 1)

        for (view in MediaView.entries) {
            for ((w, h) in listOf(10 to 10, 120 to 60, 60 to 300)) {
                val m = model(view = view, tabs = tabs("A", "B", "C"), playback = playback()).copy(keyboard = view == MediaView.SEARCH)
                val l = layout(m, area = PixelRect(0, 0, w, h))
                assertTrue(l.header.height > 0)
                l.hitTest(w / 2, h / 2)
            }
        }
    }

    @Test
    fun touchTapsOnReleaseAndScrollsOnDrag() {
        val l = layout(model())
        val row = l.cells.first { it.kind == CellKind.ROW }
        val (x, y) = centre(row.rect)
        val touch = MediaTouch()
        assertTrue(touch.press(x, y, l))
        assertEquals(MediaTarget.Item(row.item!!), touch.pressed)
        assertEquals(MediaTarget.Item(row.item!!), touch.release(x, y, l))

        // A drag past the slop scrolls and cancels the tap.
        assertTrue(touch.press(x, y, l))
        assertEquals(0, touch.drag(x, y - 4, l))
        assertEquals(26, touch.drag(x, y - 30, l))
        assertTrue(touch.scrolling)
        assertNull(touch.pressed)
        assertEquals(10, touch.drag(x, y - 40, l))
        assertNull(touch.release(x, y - 40, l))

        // Outside the media screen (the rail) isn't taken.
        assertFalse(touch.press(10, 10, l))
    }
}
