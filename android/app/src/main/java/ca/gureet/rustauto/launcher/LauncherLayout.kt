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

    /** The car's own screen. */
    data class CarScreen(override val label: String) : LauncherEntry
}

/** A tile in the launcher's grid: [icon] is the round icon, [label] the name under it. */
data class LauncherTile(val index: Int, val rect: PixelRect, val icon: PixelRect, val label: PixelRect)

/**
 * The launcher's grid, in pixels of the visible area: a title along the top
 * of [area] and the tiles under it, left to right then top to bottom, as
 * large as they can be (up to [TILE_DP]) with every entry fitting. Entries
 * that don't fit even at [MIN_TILE_DP] are left out.
 */
data class LauncherLayout(
    val area: PixelRect,
    val title: PixelRect,
    val tiles: List<LauncherTile>,
    /** Pixels per dp, [uiScale] included. */
    val unit: Float,
) {
    /** The tile at ([x], [y]), if any. */
    fun hitTest(x: Int, y: Int): Int? =
        tiles.firstOrNull { x >= it.rect.left && x < it.rect.right && y >= it.rect.top && y < it.rect.bottom }?.index

    companion object {
        const val TILE_DP = 128f
        const val MIN_TILE_DP = 88f
        const val PADDING_DP = 20f
        const val TITLE_DP = 40f

        /** The icon's share of the tile's width, and the label's height under it. */
        const val ICON_FRACTION = 0.5f
        const val LABEL_DP = 24f

        /** Lays [count] tiles out in [area] at [density] (pixels per dp), grown by [uiScale]. */
        fun compute(area: PixelRect, density: Float, uiScale: Float, count: Int): LauncherLayout {
            val unit = density * uiScale
            fun px(dp: Float) = (dp * unit).roundToInt()
            val pad = px(PADDING_DP)
            val title = PixelRect(area.left + pad, area.top + pad, (area.width - 2 * pad).coerceAtLeast(1), px(TITLE_DP))
            val gridTop = title.bottom + pad / 2
            val gridWidth = (area.width - 2 * pad).coerceAtLeast(1)
            val gridHeight = (area.bottom - pad - gridTop).coerceAtLeast(1)

            // The biggest tile, in whole dp, that fits every entry; the smallest one if none does.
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
            val rows = (gridHeight / tile).coerceAtLeast(1)
            val shown = count.coerceAtMost(columns * rows).coerceAtLeast(0)
            // Spread the columns across the width.
            val step = gridWidth / columns
            val iconSize = (tile * ICON_FRACTION).roundToInt()
            val labelHeight = px(LABEL_DP)
            val tiles = (0 until shown).map { i ->
                val left = area.left + pad + (i % columns) * step + (step - tile) / 2
                val top = gridTop + (i / columns) * tile
                val rect = PixelRect(left, top, tile, tile)
                val gap = (tile - iconSize - labelHeight) / 3
                val icon = PixelRect(left + (tile - iconSize) / 2, top + gap, iconSize, iconSize)
                val label = PixelRect(left + px(4f), icon.bottom + gap, (tile - px(8f)).coerceAtLeast(1), labelHeight)
                LauncherTile(i, rect, icon, label)
            }
            return LauncherLayout(area, title, tiles, unit)
        }
    }
}
