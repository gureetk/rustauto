package ca.gureet.rustauto.messages

import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.DashboardLayout
import ca.gureet.rustauto.dashboard.DashboardMode
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.PlayerSlots
import ca.gureet.rustauto.dashboard.PlayerStyle
import kotlin.math.roundToInt

/** How a banner arranges its insides. */
enum class BannerShape {
    /** A card as tall as it's wide or taller: name, two lines, two labelled buttons. */
    CARD,

    /** The whole Now Playing panel, laid out like it: app, big avatar, name, several lines, buttons. */
    PANEL,

    /** One row: avatar, name and words, round read-aloud and reply buttons. */
    ROW,
}

/** Something on rustauto's message banner or panel that takes a tap. */
sealed interface MessageTarget {
    data object BannerOpen : MessageTarget
    data object BannerRead : MessageTarget
    data object BannerReply : MessageTarget
    data object Back : MessageTarget
    data object ReadAloud : MessageTarget
    data object Reply : MessageTarget
    data object MarkRead : MessageTarget
    data class Suggestion(val index: Int) : MessageTarget
    data class QuickReply(val index: Int) : MessageTarget
    data object Undo : MessageTarget
    data class Row(val index: Int) : MessageTarget
    data object MarkAllRead : MessageTarget

    /** The panel's background: it takes the finger so nothing under it does. */
    data object Panel : MessageTarget
}

/** Where a banner goes and its buttons. */
data class BannerLayout(
    val frame: PixelRect,
    val shape: BannerShape,
    val avatar: PixelRect,
    /** The name, app and words. */
    val text: PixelRect,
    /** Lines of the message the text area has room for. */
    val lines: Int,
    val read: PixelRect,
    /** Zero-sized when the app gave no reply action. */
    val reply: PixelRect,
    /** Whether [read] and [reply] are pills with words (else round icon buttons). */
    val labelled: Boolean,
    /** Pixels per dp at the banner's size. */
    val unit: Float,
) {
    fun hitTest(x: Int, y: Int, slop: Int): MessageTarget? = when {
        read.contains(x, y, slop) -> MessageTarget.BannerRead
        reply.contains(x, y, slop) -> MessageTarget.BannerReply
        frame.contains(x, y) -> MessageTarget.BannerOpen
        else -> null
    }
}

/**
 * Places a message banner in the music player's spot, sharing it with the
 * music (the design's option B, side by side):
 *
 * - landscape split screen: a banner card at the top of the player's place,
 *   and the music as a smaller card under it (art beside the title, then
 *   the progress bar and buttons). A place too short for both is covered
 *   whole instead;
 * - portrait split screen: the left of the music strip, with the music
 *   shrunk to its art, Play/Pause and Next on the right;
 * - full screen: beside the mini player, which shrinks the same way, in its
 *   corner; or that corner on its own when there's no mini player. It
 *   leaves the trip card in the map's bottom left corner uncovered: beside
 *   it, or above it when that's too narrow.
 *
 * The map is never covered on a split screen.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
object BannerPlacement {
    const val ROW_HEIGHT_DP = 80f
    const val ROW_WIDTH_DP = 400f
    /** The narrowest row beside the trip card, before it goes above it. */
    const val ROW_MIN_WIDTH_DP = 300f
    const val CARD_PAD_DP = 12f
    /** The countdown line along the card's top edge. */
    const val COUNTDOWN_DP = 4f
    const val AVATAR_CARD_DP = 44f
    const val AVATAR_ROW_DP = 44f
    const val BUTTON_DP = 48f
    const val REPLY_WIDTH_DP = 76f
    const val LINE_DP = 22f
    /** The smallest music card worth keeping under a banner. */
    const val MUSIC_CARD_MIN_DP = 200f

    /**
     * The dashboard with its player rearranged for a banner, and the banner.
     * [corner] is the mini player setting, for full screen without one.
     * Without [canReply] the banner has no Reply button.
     */
    fun place(d: DashboardLayout, corner: PlayerPosition, canReply: Boolean = true): Pair<DashboardLayout, BannerLayout> {
        val slots = d.player
        val unit = d.density * d.uiScale
        fun px(dp: Float): Int = (dp * unit).roundToInt()
        val margin = px(DashboardLayout.MARGIN_DP)

        if (slots != null && slots.style == PlayerStyle.PANEL) {
            val frame = slots.frame
            val room = frame.height - margin - px(MUSIC_CARD_MIN_DP)
            val lines = if (room >= cardHeight(2, unit)) 2 else 1
            if (room < cardHeight(1, unit)) return d.copy(player = null) to panel(frame, unit, canReply)
            val banner = PixelRect(frame.left, frame.top, frame.width, cardHeight(lines, unit))
            val music = PixelRect(frame.left, banner.bottom + margin, frame.width, frame.bottom - banner.bottom - margin)
            return d.copy(player = musicCard(slots, music, unit)) to card(banner, lines, unit, canReply)
        }

        if (slots != null && slots.style == PlayerStyle.STRIP) {
            // The strip is drawn at its own dp size, not the UI scale.
            val stripUnit = d.density
            val strip = slots.frame
            val music = compactPlayer(slots, strip, rightAligned = true, stripUnit)
            val gap = (DashboardLayout.MARGIN_DP * stripUnit).roundToInt()
            val banner = PixelRect(strip.left, strip.top, (music.frame.left - gap - strip.left).coerceAtLeast(1), strip.height)
            return d.copy(player = music) to row(banner, stripUnit, canReply)
        }

        // Full screen: the mini player's corner.
        val map = d.map
        val width = px(ROW_WIDTH_DP).coerceAtMost(map.width - 2 * margin).coerceAtLeast(1)
        // Between [left] and [right] on [bottom], at the end the corner says, without covering the trip card.
        fun banner(left: Int, right: Int, bottom: Int, height: Int, atRight: Boolean): PixelRect {
            fun at(from: Int): PixelRect {
                val w = width.coerceAtMost(right - from).coerceAtLeast(1)
                return PixelRect(if (atRight) right - w else from, bottom - height, w, height)
            }
            val trip = d.nav.eta?.takeIf { it.right + margin > at(left).left && it.bottom > bottom - height && it.top < bottom } ?: return at(left)
            val beside = at(trip.right + margin)
            return if (beside.width >= px(ROW_MIN_WIDTH_DP)) beside else at(left).let { it.copy(top = trip.top - margin - height) }
        }
        if (slots == null || !slots.mini) {
            val frame = banner(map.left + margin, map.right - margin, map.bottom - margin, px(ROW_HEIGHT_DP), atRight = corner != PlayerPosition.LEFT)
            return d to row(frame, unit, canReply)
        }
        val mini = slots.frame
        val onLeft = mini.left < map.left + map.width / 2
        val music = compactPlayer(slots, mini, rightAligned = !onLeft, unit)
        val frame = banner(
            left = if (onLeft) music.frame.right + margin else map.left + margin,
            right = if (onLeft) map.right - margin else music.frame.left - margin,
            bottom = mini.bottom,
            height = mini.height,
            atRight = !onLeft,
        )
        return d.copy(player = music) to row(frame, unit, canReply)
    }

    /**
     * A banner over the full-screen media app ([area], beside the rail): a
     * row in its top right, over the app's header rather than the playback
     * buttons at the bottom.
     */
    fun overMedia(area: PixelRect, density: Float, uiScale: Float, canReply: Boolean = true): BannerLayout {
        val unit = density * uiScale
        fun px(dp: Float): Int = (dp * unit).roundToInt()
        val margin = (DashboardLayout.MARGIN_DP * density).roundToInt()
        val width = px(ROW_WIDTH_DP).coerceAtMost(area.width - 2 * margin).coerceAtLeast(1)
        val height = px(ROW_HEIGHT_DP).coerceAtMost(area.height - 2 * margin).coerceAtLeast(1)
        return row(PixelRect(area.right - margin - width, area.top + margin, width, height), unit, canReply)
    }

    /**
     * The split-screen player as a smaller card under a banner: art beside
     * the title and artist, the progress bar, and the buttons along the bottom.
     */
    private fun musicCard(slots: PlayerSlots, area: PixelRect, unit: Float): PlayerSlots {
        fun px(dp: Float): Int = (dp * unit).roundToInt()
        val pad = px(14f)
        val art = PixelRect(area.left + pad, area.top + pad, px(80f), px(80f))
        val textLeft = art.right + px(12f)
        val textHeight = px(42f)
        val text = PixelRect(textLeft, art.top + (art.height - textHeight) / 2, (area.right - pad - textLeft).coerceAtLeast(1), textHeight)
        val progress = PixelRect(area.left + pad, art.bottom + px(14f), (area.width - 2 * pad).coerceAtLeast(1), px(4f))
        val play = px(64f)
        val skip = px(52f)
        val gap = px(10f)
        val playTop = area.bottom - pad - play
        val buttonsLeft = area.left + (area.width - (skip + gap + play + gap + skip)) / 2
        val skipTop = playTop + (play - skip) / 2
        val previous = PixelRect(buttonsLeft, skipTop, skip, skip)
        val playPause = PixelRect(previous.right + gap, playTop, play, play)
        val next = PixelRect(playPause.right + gap, skipTop, skip, skip)
        return slots.copy(
            frame = area,
            source = null,
            art = art,
            text = text,
            progress = progress,
            previous = previous,
            playPause = playPause,
            next = next,
            progressTimes = false,
            titleDp = 20f,
            artistDp = 15f,
            titleLineDp = 24f,
            artistLineDp = 18f,
            playIconDp = 30f,
            artCornerDp = 18f,
            centreText = true,
        )
    }

    /** The player shrunk to its art, Play/Pause and Next at one end of [area]. */
    private fun compactPlayer(slots: PlayerSlots, area: PixelRect, rightAligned: Boolean, unit: Float): PlayerSlots {
        fun px(dp: Float): Int = (dp * unit).roundToInt()
        val h = area.height
        val pad = px(10f)
        val art = px(72f).coerceAtMost(h - px(16f)).coerceAtLeast(1)
        val play = px(if (slots.mini) 56f else 64f).coerceAtMost(h - px(12f)).coerceAtLeast(1)
        val next = px(48f).coerceAtMost(play)
        val gap = px(10f)
        val width = pad + art + gap + play + px(6f) + next + pad
        val left = if (rightAligned) area.right - width else area.left
        val frame = PixelRect(left, area.top, width, h)
        val artRect = PixelRect(left + pad, area.top + (h - art) / 2, art, art)
        val playRect = PixelRect(artRect.right + gap, area.top + (h - play) / 2, play, play)
        val nextRect = PixelRect(playRect.right + px(6f), area.top + (h - next) / 2, next, next)
        return slots.copy(
            frame = frame,
            source = null,
            art = artRect,
            text = PixelRect(artRect.right, area.top, 0, 0),
            progress = null,
            previous = PixelRect(playRect.left, playRect.top, 0, 0),
            playPause = playRect,
            next = nextRect,
            showPrevious = false,
            playIconDp = 26f,
            skipIconDp = 24f,
        )
    }

    /**
     * A card's height with room for [lines] of the message: the countdown
     * and padding, the avatar beside the name, the words, then the buttons.
     */
    fun cardHeight(lines: Int, unit: Float): Int =
        ((COUNTDOWN_DP + CARD_PAD_DP + AVATAR_CARD_DP + 8f + LINE_DP * lines + 6f + BUTTON_DP + CARD_PAD_DP) * unit).roundToInt()

    /**
     * Read and Reply side by side across [left]..[right], Reply [replyWidth]
     * wide (half the room when 0), or Read alone across it without [canReply].
     */
    private fun pair(
        left: Int,
        right: Int,
        top: Int,
        height: Int,
        gap: Int,
        canReply: Boolean,
        replyWidth: Int = 0,
    ): Pair<PixelRect, PixelRect> {
        if (!canReply) return PixelRect(left, top, right - left, height) to PixelRect(right, top, 0, 0)
        val replyW = if (replyWidth > 0) replyWidth.coerceAtMost((right - left - gap) / 2) else (right - left - gap) / 2
        val read = PixelRect(left, top, right - left - gap - replyW, height)
        return read to PixelRect(read.right + gap, top, right - (read.right + gap), height)
    }

    private fun card(frame: PixelRect, lines: Int, unit: Float, canReply: Boolean): BannerLayout {
        fun px(dp: Float): Int = (dp * unit).roundToInt()
        val pad = px(CARD_PAD_DP)
        val avatar = PixelRect(frame.left + pad, frame.top + px(COUNTDOWN_DP) + pad, px(AVATAR_CARD_DP), px(AVATAR_CARD_DP))
        val buttonTop = frame.bottom - pad - px(BUTTON_DP)
        val (read, reply) = pair(frame.left + pad, frame.right - pad, buttonTop, px(BUTTON_DP), px(8f), canReply, px(REPLY_WIDTH_DP))
        val text = PixelRect(frame.left + pad, avatar.top, frame.width - 2 * pad, buttonTop - px(6f) - avatar.top)
        return BannerLayout(frame, BannerShape.CARD, avatar, text, lines, read, reply, labelled = true, unit = unit)
    }

    private fun panel(frame: PixelRect, unit: Float, canReply: Boolean): BannerLayout {
        fun px(dp: Float): Int = (dp * unit).roundToInt()
        val pad = px(16f)
        val buttonTop = frame.bottom - px(23f) - px(56f)
        val (read, reply) = pair(frame.left + pad, frame.right - pad, buttonTop, px(56f), px(8f), canReply)
        val avatarSize = px(88f).coerceAtMost(frame.width - 2 * pad)
        val avatarTop = frame.top + px(18f) + px(18f) + px(14f)
        val avatar = PixelRect(frame.left + (frame.width - avatarSize) / 2, avatarTop, avatarSize, avatarSize)
        val textTop = avatar.bottom + px(14f)
        val text = PixelRect(frame.left + pad, textTop, frame.width - 2 * pad, (buttonTop - px(14f) - textTop).coerceAtLeast(0))
        // The name's line, then as many lines of the message as fit.
        val lines = ((text.height - px(32f)) / px(LINE_DP)).coerceIn(1, 4)
        return BannerLayout(frame, BannerShape.PANEL, avatar, text, lines, read, reply, labelled = true, unit = unit)
    }

    /** One row: avatar, words, and either round buttons or (with room) labelled pills. */
    private fun row(frame: PixelRect, unit: Float, canReply: Boolean): BannerLayout {
        fun px(dp: Float): Int = (dp * unit).roundToInt()
        val h = frame.height
        val avatarSize = px(if (h >= px(100f)) 56f else AVATAR_ROW_DP).coerceAtMost(h - px(12f)).coerceAtLeast(1)
        val avatar = PixelRect(frame.left + px(14f), frame.top + (h - avatarSize) / 2, avatarSize, avatarSize)
        // Labelled pills on a wide, tall banner (a portrait strip); round buttons otherwise.
        val labelled = h >= px(100f) && frame.width >= px(640f)
        val readWidth = if (labelled) px(140f) else px(BUTTON_DP)
        val replyWidth = if (labelled) px(104f) else px(BUTTON_DP)
        val buttonHeight = if (labelled) px(56f) else px(BUTTON_DP)
        val gap = px(if (labelled) 10f else 8f)
        val buttonTop = frame.top + (h - buttonHeight) / 2
        val reply = if (canReply) {
            PixelRect(frame.right - px(12f) - replyWidth, buttonTop, replyWidth, buttonHeight)
        } else {
            PixelRect(frame.right - px(12f) + gap, buttonTop, 0, 0)
        }
        val read = PixelRect(reply.left - gap - readWidth, buttonTop, readWidth, buttonHeight)
        val textLeft = avatar.right + px(12f)
        val text = PixelRect(textLeft, frame.top, (read.left - px(12f) - textLeft).coerceAtLeast(1), h)
        val lines = if (h >= px(96f)) 2 else 1
        return BannerLayout(frame, BannerShape.ROW, avatar, text, lines, read, reply, labelled, unit)
    }
}

/** What the message panel shows. */
sealed interface MessageView {
    val key: String?

    /** A conversation's latest messages, with Read aloud, Reply and Mark read. */
    data class Thread(override val key: String) : MessageView

    /** Quick replies for a conversation. */
    data class Replies(override val key: String) : MessageView

    /** A reply about to go, with a few seconds to undo it, then sent. */
    data class Sending(override val key: String, val text: String) : MessageView

    /**
     * A list of conversations: the unread ones, from the rail's messages
     * button, or one messaging [app]'s (titled [label]), from its launcher tile.
     */
    data class Inbox(val app: String? = null, val label: String? = null) : MessageView {
        override val key: String? get() = null
    }
}

/**
 * The message panel on the car screen: beside the map where the Now Playing
 * panel goes on a landscape screen (wider than it), or rising from the
 * bottom over the music strip on a portrait one, so the map and the turn
 * card stay in view. Sizes are dp scaled by the head unit's dpi and the
 * dashboard's UI scale.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
data class MessageLayout(
    val frame: PixelRect,
    /**
     * In split screen, the part of the screen the panel stands in for: the
     * music's side, margins included. Not drawn (the panel card covers the
     * player), but it takes taps so none reach the player around the card.
     * Null in full screen.
     */
    val column: PixelRect?,
    /** The panel fills the screen beside the rail, like any full-screen app. */
    val fullScreen: Boolean,
    /** Pixels per dp. */
    val unit: Float,
    val back: PixelRect,
    /** Title and subtitle beside the back button (and the avatar, for a conversation). */
    val title: PixelRect,
    val avatar: PixelRect?,
    /** Where the messages go (a conversation or a reply being sent). */
    val bubbles: PixelRect?,
    /** Labels over the suggestions and the quick replies. */
    val labels: List<PixelRect>,
    /** Big buttons with an icon over the word (a narrow panel), else pills with both side by side. */
    val stackedButtons: Boolean,
    val targets: List<Pair<MessageTarget, PixelRect>>,
    /** The sending bar, with the undo button in [targets]. */
    val sendingBar: PixelRect?,
) {
    fun px(dp: Float): Float = dp * unit

    fun rectOf(target: MessageTarget): PixelRect? = targets.firstOrNull { it.first == target }?.second

    /** What's under ([x], [y]), allowing [slop] pixels around buttons; [MessageTarget.Panel] elsewhere on the panel. */
    fun hitTest(x: Int, y: Int, slop: Int): MessageTarget? {
        val button = PixelRect.nearest(targets, x, y, slop) { it.second }?.first
        if (button != null) return button
        if (frame.contains(x, y)) return MessageTarget.Panel
        column?.let { if (it.contains(x, y)) return MessageTarget.Panel }
        return null
    }

    /**
     * The part of the screen the panel takes from the map. Null in full
     * screen: there's no map left to move aside, and it's to be where it was
     * when the panel goes.
     */
    val covered: PixelRect? get() = if (fullScreen) null else column ?: frame

    companion object {
        const val PANEL_FRACTION = 0.52f
        const val PANEL_MIN_DP = 340f
        const val PANEL_MAX_DP = 520f
        const val PORTRAIT_FRACTION = 0.55f
        const val PORTRAIT_MIN_DP = 320f
        const val PORTRAIT_MAX_DP = 460f
        const val PAD_DP = 16f
        const val HEADER_DP = 48f
        const val GAP_DP = 16f
        const val MARK_ALL_WIDTH_DP = 152f
        const val INBOX_ROW_DP = 76f
        const val LABEL_DP = 18f

        /**
         * Lays the panel out for [view] over the dashboard [d]. [suggestions],
         * [replies] and [rows] are how many suggestions, quick replies and
         * inbox rows there are; only those that fit get a place.
         * [canMarkRead] says whether the conversation's app can be told it
         * was read (and, for the inbox, whether any can); [canReply] whether
         * it takes a reply. With [fullScreen] it's as big as the other apps.
         */
        fun compute(
            d: DashboardLayout,
            view: MessageView,
            suggestions: Int = 0,
            replies: Int = 0,
            rows: Int = 0,
            canMarkRead: Boolean = true,
            canReply: Boolean = true,
            fullScreen: Boolean = false,
        ): MessageLayout {
            val unit = d.density * d.uiScale
            fun px(dp: Float): Int = (dp * unit).roundToInt()
            val margin = (DashboardLayout.MARGIN_DP * d.density).roundToInt()

            val frame: PixelRect
            val column: PixelRect?
            if (fullScreen) {
                frame = d.appArea(fullScreen = true)
                column = null
            } else if (!d.portrait) {
                val available = d.width - d.rail.right
                val width = (available * PANEL_FRACTION).roundToInt()
                    .coerceIn(px(PANEL_MIN_DP), px(PANEL_MAX_DP))
                    .coerceAtMost(available - 2 * margin)
                    .coerceAtLeast(1)
                frame = PixelRect(d.width - margin - width, margin, width, (d.height - 2 * margin).coerceAtLeast(1))
                column = if (d.mode == DashboardMode.SPLIT) {
                    PixelRect(frame.left - margin, 0, d.width - (frame.left - margin), d.height)
                } else {
                    null
                }
            } else {
                val available = d.rail.top
                val height = (available * PORTRAIT_FRACTION).roundToInt()
                    .coerceIn(px(PORTRAIT_MIN_DP), px(PORTRAIT_MAX_DP))
                    .coerceAtMost(available - 2 * margin)
                    .coerceAtLeast(1)
                frame = PixelRect(margin, d.rail.top - margin - height, (d.width - 2 * margin).coerceAtLeast(1), height)
                column = PixelRect(0, frame.top - margin, d.width, d.rail.top - (frame.top - margin))
            }

            val pad = px(PAD_DP)
            val left = frame.left + pad
            val inner = (frame.width - 2 * pad).coerceAtLeast(1)
            val right = frame.right - pad
            val back = PixelRect(left, frame.top + pad, px(HEADER_DP), px(HEADER_DP))
            val headerBottom = back.bottom
            val contentTop = headerBottom + px(GAP_DP)
            val stacked = frame.width < px(600f)
            val targets = mutableListOf<Pair<MessageTarget, PixelRect>>()
            val labels = mutableListOf<PixelRect>()
            var avatar: PixelRect? = null
            var bubbles: PixelRect? = null
            var bar: PixelRect? = null
            var titleRight = right

            when (view) {
                is MessageView.Thread -> {
                    targets += MessageTarget.Back to back
                    avatar = PixelRect(back.right + px(12f), back.top + px(2f), px(44f), px(44f))
                    val rowHeight = px(if (stacked) 64f else 60f)
                    val gap = px(if (stacked) 8f else 10f)
                    val buttons = buildList {
                        add(MessageTarget.ReadAloud)
                        if (canReply) add(MessageTarget.Reply)
                        if (canMarkRead) add(MessageTarget.MarkRead)
                    }
                    val top = frame.bottom - pad - rowHeight
                    val each = (inner - gap * (buttons.size - 1)) / buttons.size
                    buttons.forEachIndexed { i, target ->
                        val x = left + i * (each + gap)
                        val w = if (i == buttons.lastIndex) right - x else each
                        targets += target to PixelRect(x, top, w, rowHeight)
                    }
                    bubbles = PixelRect(left, contentTop, inner, (top - px(GAP_DP) - contentTop).coerceAtLeast(0))
                }
                is MessageView.Replies -> {
                    targets += MessageTarget.Back to back
                    var y = contentTop
                    val bottom = frame.bottom - pad
                    if (suggestions > 0) {
                        labels += PixelRect(left, y, inner, px(LABEL_DP))
                        y += px(LABEL_DP) + px(8f)
                        val chip = px(48f)
                        val gap = px(8f)
                        val each = (inner - gap * (suggestions - 1)) / suggestions
                        for (i in 0 until suggestions) {
                            val x = left + i * (each + gap)
                            targets += MessageTarget.Suggestion(i) to PixelRect(x, y, if (i == suggestions - 1) right - x else each, chip)
                        }
                        y += chip + px(GAP_DP)
                    }
                    if (replies > 0) {
                        labels += PixelRect(left, y, inner, px(LABEL_DP))
                        y += px(LABEL_DP) + px(8f)
                        val columns = if (stacked) 1 else 2
                        val rowHeight = px(if (columns == 1) 52f else 56f)
                        val gap = px(8f)
                        val each = (inner - gap * (columns - 1)) / columns
                        for (i in 0 until replies) {
                            val row = i / columns
                            val col = i % columns
                            val top = y + row * (rowHeight + gap)
                            if (top + rowHeight > bottom) break
                            val x = left + col * (each + gap)
                            targets += MessageTarget.QuickReply(i) to PixelRect(x, top, if (col == columns - 1) right - x else each, rowHeight)
                        }
                    }
                }
                is MessageView.Sending -> {
                    targets += MessageTarget.Undo to back
                    avatar = PixelRect(back.right + px(12f), back.top + px(2f), px(44f), px(44f))
                    val barHeight = px(64f)
                    val sendingBar = PixelRect(left, frame.bottom - pad - barHeight, inner, barHeight)
                    bar = sendingBar
                    val undoWidth = px(120f).coerceAtMost(inner / 2)
                    val undoHeight = px(48f)
                    targets += MessageTarget.Undo to PixelRect(
                        sendingBar.right - px(8f) - undoWidth,
                        sendingBar.top + (barHeight - undoHeight) / 2,
                        undoWidth,
                        undoHeight,
                    )
                    bubbles = PixelRect(left, contentTop, inner, (sendingBar.top - px(GAP_DP) - contentTop).coerceAtLeast(0))
                }
                is MessageView.Inbox -> {
                    targets += MessageTarget.Back to back
                    if (canMarkRead && rows > 0) {
                        val width = px(MARK_ALL_WIDTH_DP).coerceAtMost(inner / 2)
                        val height = px(44f)
                        val markAll = PixelRect(right - width, back.top + (back.height - height) / 2, width, height)
                        targets += MessageTarget.MarkAllRead to markAll
                        titleRight = markAll.left - px(8f)
                    }
                    val rowHeight = px(INBOX_ROW_DP)
                    val gap = px(8f)
                    for (i in 0 until rows) {
                        val top = contentTop + i * (rowHeight + gap)
                        if (top + rowHeight > frame.bottom - pad) break
                        targets += MessageTarget.Row(i) to PixelRect(left, top, inner, rowHeight)
                    }
                }
            }

            val titleLeft = (avatar?.right ?: back.right) + px(12f)
            val title = PixelRect(titleLeft, back.top, (titleRight - titleLeft).coerceAtLeast(1), back.height)
            return MessageLayout(
                frame = frame,
                column = column,
                fullScreen = fullScreen,
                unit = unit,
                back = back,
                title = title,
                avatar = avatar,
                bubbles = bubbles,
                labels = labels,
                stackedButtons = stacked,
                targets = targets,
                sendingBar = bar,
            )
        }
    }
}
