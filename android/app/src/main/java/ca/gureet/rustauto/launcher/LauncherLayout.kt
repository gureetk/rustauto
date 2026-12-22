package ca.gureet.rustauto.launcher

import android.content.ComponentName
import ca.gureet.rustauto.compositor.PixelRect
import kotlin.math.roundToInt

/** Something the app launcher can open. */
sealed interface LauncherEntry {
    val label: String

    /** A car app (a navigation app draws its own map): rustauto switches the session to it. */
    data class CarApp(val component: ComponentName, override val label: String) : LauncherEntry

    /** A media app: opens on the media screen. */
    data class MediaApp(val packageName: String, override val label: String) : LauncherEntry

    /** rustauto's phone screen: the call, recents, contacts and a keypad. */
    data class Phone(override val label: String) : LauncherEntry

    /** A messaging app: its conversations open in the message panel. */
    data class MessagingApp(val packageName: String, override val label: String) : LauncherEntry

    /** The car's own screen. */
    data class CarScreen(override val label: String) : LauncherEntry

    companion object {
        /**
         * The launcher's tiles in order: the car apps, the phone (on a phone
         * that makes calls), the messaging apps but the ones turned off in
         * the settings ([muted]), the media apps, and the car's screen. An
         * app that's also a car or media app keeps only that tile.
         */
        fun list(
            car: List<CarApp>,
            phone: Phone?,
            messaging: List<MessagingApp>,
            media: List<MediaApp>,
            muted: Set<String>,
            carScreen: CarScreen,
        ): List<LauncherEntry> {
            val taken = HashSet<String>()
            car.mapTo(taken) { it.component.packageName }
            media.mapTo(taken) { it.packageName }
            return buildList {
                addAll(car)
                if (phone != null) add(phone)
                messaging.filterTo(this) { it.packageName !in muted && it.packageName !in taken }
                addAll(media)
                add(carScreen)
            }
        }
    }
}

/** A tile in the launcher's grid: [icon] is the round icon, [label] the name under it. */
data class LauncherTile(val index: Int, val rect: PixelRect, val icon: PixelRect, val label: PixelRect)

/**
 * The launcher's grid, in pixels of the visible area: a title along the top
 * of [area] and the tiles under it, left to right then top to bottom, as
 * large as they can be (up to [TILE_DP]) with every entry fitting. When
 * they don't fit even at [MIN_TILE_DP], the grid scrolls: [tiles] are the
 * ones at least partly inside [grid] at [scroll], and the painter clips
 * them to it.
 */
data class LauncherLayout(
    val area: PixelRect,
    val title: PixelRect,
    /** Where the tiles go and scroll; they're clipped to it. */
    val grid: PixelRect,
    val tiles: List<LauncherTile>,
    /** Pixels per dp, [uiScale] included. */
    val unit: Float,
    /** How far the grid is scrolled, 0 to [maxScroll]. */
    val scroll: Int = 0,
    val maxScroll: Int = 0,
    /** The height of all the rows together. */
    val contentHeight: Int = 0,
) {
    /** The tile at ([x], [y]), if any: only where the grid shows it. */
    fun hitTest(x: Int, y: Int): Int? {
        if (!inside(grid, x, y)) return null
        return tiles.firstOrNull { inside(it.rect, x, y) }?.index
    }

    /** Tile [index], if it's on screen. */
    fun tile(index: Int): LauncherTile? = tiles.firstOrNull { it.index == index }

    companion object {
        const val TILE_DP = 128f
        const val MIN_TILE_DP = 88f
        const val PADDING_DP = 20f
        const val TITLE_DP = 40f

        /** The icon's share of the tile's width, and the label's height under it. */
        const val ICON_FRACTION = 0.5f
        const val LABEL_DP = 24f

        /**
         * Lays [count] tiles out in [area] at [density] (pixels per dp), grown
         * by [uiScale], scrolled [scroll] pixels (clamped to what there is).
         */
        fun compute(area: PixelRect, density: Float, uiScale: Float, count: Int, scroll: Int = 0): LauncherLayout {
            val unit = density * uiScale
            fun px(dp: Float) = (dp * unit).roundToInt()
            val pad = px(PADDING_DP)
            val title = PixelRect(area.left + pad, area.top + pad, (area.width - 2 * pad).coerceAtLeast(1), px(TITLE_DP))
            val gridTop = title.bottom + pad / 2
            val gridWidth = (area.width - 2 * pad).coerceAtLeast(1)
            val gridHeight = (area.bottom - pad - gridTop).coerceAtLeast(1)
            val grid = PixelRect(area.left + pad, gridTop, gridWidth, gridHeight)

            // The biggest tile, in steps of 4 dp, that fits every entry; the smallest one (and scrolling) if none does.
            var tile = px(MIN_TILE_DP).coerceAtLeast(1)
            var dp = TILE_DP
            while (dp >= MIN_TILE_DP) {
                val size = px(dp).coerceAtLeast(1)
                val columns = (gridWidth / size).coerceAtLeast(1)
                val rows = (gridHeight / size).coerceAtLeast(1)
                if (columns * rows >= count) {
                    tile = size
                    break
                }
                dp -= 4f
            }
            val columns = (gridWidth / tile).coerceAtLeast(1)
            val shown = count.coerceAtLeast(0)
            val rows = (shown + columns - 1) / columns
            val contentHeight = rows * tile
            val maxScroll = (contentHeight - gridHeight).coerceAtLeast(0)
            val s = scroll.coerceIn(0, maxScroll)
            // Spread the columns across the width.
            val step = gridWidth / columns
            val iconSize = (tile * ICON_FRACTION).roundToInt()
            val labelHeight = px(LABEL_DP)
            val gap = (tile - iconSize - labelHeight) / 3
            val tiles = (0 until shown).mapNotNull { i ->
                val top = gridTop + (i / columns) * tile - s
                if (top >= grid.bottom || top + tile <= grid.top) return@mapNotNull null
                val left = grid.left + (i % columns) * step + (step - tile) / 2
                val rect = PixelRect(left, top, tile, tile)
                val icon = PixelRect(left + (tile - iconSize) / 2, top + gap, iconSize, iconSize)
                val label = PixelRect(left + px(4f), icon.bottom + gap, (tile - px(8f)).coerceAtLeast(1), labelHeight)
                LauncherTile(i, rect, icon, label)
            }
            return LauncherLayout(area, title, grid, tiles, unit, s, maxScroll, contentHeight)
        }

        private fun inside(r: PixelRect, x: Int, y: Int) = x >= r.left && x < r.right && y >= r.top && y < r.bottom
    }
}
