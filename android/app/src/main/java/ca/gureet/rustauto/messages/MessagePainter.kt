package ca.gureet.rustauto.messages

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import androidx.core.graphics.PathParser
import ca.gureet.rustauto.compositor.CanvasLayer
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.theme.Appearance
import ca.gureet.rustauto.theme.CarTheme
import ca.gureet.rustauto.theme.Motion
import ca.gureet.rustauto.theme.WidgetCards
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One message as the car screen shows it. */
data class BubbleItem(val sender: String?, val text: String, val time: String)

/** A conversation as the car screen shows it: its words already cut down to what's drawn. */
data class ShownConversation(
    val key: String,
    val title: String,
    val appLabel: String,
    val group: Boolean,
    /** The unread messages, oldest first; the panel shows the newest that fit. */
    val bubbles: List<BubbleItem>,
    val avatar: Bitmap?,
    val appIcon: Bitmap?,
    /** Marked read (by the driver, or by reading it to the end) while it's open. */
    val read: Boolean = false,
) {
    val unreadCount: Int get() = bubbles.size
}

/** A row in the list of unread conversations. */
data class InboxItem(
    val title: String,
    val preview: String,
    val time: String,
    val count: Int,
    val avatar: Bitmap?,
    val appIcon: Bitmap?,
)

/** The banner for a new message. */
data class BannerFrame(
    val layout: BannerLayout,
    val conversation: ShownConversation,
    /** The newest message, or several, as one line of words. */
    val preview: String,
    /** The banner's time, drawn as a line that shrinks smoothly. */
    val countdown: Countdown,
    /** False when the settings hide the words: only who it's from. */
    val showText: Boolean,
    val speaking: Boolean,
)

/** The message panel. */
data class PanelFrame(
    val layout: MessageLayout,
    val view: MessageView,
    /** The conversation shown, for every view but the inbox. */
    val conversation: ShownConversation?,
    val inbox: List<InboxItem>,
    val suggestions: List<String>,
    val replies: List<String>,
    val speaking: Boolean,
    /** The time to undo, while a reply waits to go. */
    val sendCountdown: Countdown?,
    /** The reply went. */
    val sent: Boolean,
    /** The app didn't take the reply. */
    val sendFailed: Boolean = false,
)

/**
 * Up to two initials for an avatar ("Jordan Lee" → "JL"): the first and last
 * words' first letters. "#" for a phone number with no name, "?" for nothing.
 */
internal fun initials(name: String): String {
    val firsts = name.trim().split(WHITESPACE).mapNotNull { word -> word.firstOrNull { it.isLetter() } }
    if (firsts.isEmpty()) return if (name.any { it.isDigit() }) "#" else "?"
    val letters = if (firsts.size == 1) firsts else listOf(firsts.first(), firsts.last())
    return letters.joinToString("") { it.uppercaseChar().toString() }
}

private val WHITESPACE = Regex("\\s+")

/** Everything rustauto's message layer shows at one moment. */
data class MessageFrame(
    val banner: BannerFrame?,
    val panel: PanelFrame?,
    /** What's under the driver's finger. */
    val pressed: MessageTarget?,
    /** Day or night colours, the same as the dashboard's. */
    val theme: CarTheme = CarTheme.NIGHT,
) {
    /** A countdown is running: paint every frame so it moves smoothly. */
    val animating: Boolean
        get() = banner?.countdown?.running == true || panel?.sendCountdown?.running == true
}

/**
 * Paints Milestone 6's message banner or panel ([part]) in its own layer
 * over the dashboard, as the design's widget cards: [CarTheme.surface] cards
 * with 28 dp corners, tonal buttons, and the accent only on Reply. The
 * banner's countdown runs along its top edge. Nothing is drawn over the rail.
 *
 * The banner and the panel each have their own layer so they fade and slide
 * in and out by moving the layer on the GPU ([motion]), with no painting
 * while they move; they often move at once (a tap on the banner opens the
 * panel). The layer shows itself while there's something to show
 * ([lingering]), so its owner leaves it not [CanvasLayer.visible].
 *
 * Painted on the compositor's GL thread, only when the frame changes (every
 * frame while a countdown runs; then only the banner's countdown line).
 */
class MessagePainter(private val part: Part) : CanvasLayer.Painter {
    /** Which of the two this painter draws. */
    enum class Part { BANNER, PANEL }

    private val frame = AtomicReference<MessageFrame?>(null)
    private val painted = AtomicReference<MessageFrame?>(null)

    private val cards = WidgetCards()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val iconStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val picture = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val rect = RectF()
    private val path = Path()
    private val medium = Typeface.create(Typeface.DEFAULT, 500, false)
    private val semibold = Typeface.create(Typeface.DEFAULT, 600, false)
    private val italic = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)

    /** The colours of the frame being painted. */
    private var t: CarTheme = CarTheme.NIGHT

    /** Sets what to paint next, keeping only this painter's [part]. Any thread. */
    fun show(next: MessageFrame?) {
        frame.set(
            when (part) {
                Part.BANNER -> next?.takeIf { it.banner != null }?.copy(panel = null)
                Part.PANEL -> next?.takeIf { it.panel != null }?.copy(banner = null)
            },
        )
    }

    // GL thread only from here on.

    /** In (1) or out (0), with the design's motion. */
    private val appearance = Appearance()

    /** The launcher tile the panel opens from next, set on the main thread ([openFrom]). */
    private val nextOrigin = AtomicReference<PixelRect?>(null)

    /** The tile the panel is growing out of, while it comes in. */
    private var origin: PixelRect? = null

    /** The last frame shown, kept on screen while it goes out. */
    private var last: MessageFrame? = null

    /** The layer's height at the last paint, for the side a banner slides from. */
    private var height = 0

    /** The frame [dirty] clipped the next paint for; that paint draws it, not a newer one. */
    private var clipFor: MessageFrame? = null

    private var paints = 0
    private var paintNanos = 0L
    private var slowestNanos = 0L

    /**
     * The next time the panel opens, it grows out of [tile] (a messaging
     * app's launcher icon) instead of sliding in. Main thread, before [show].
     */
    fun openFrom(tile: PixelRect?) {
        nextOrigin.set(tile)
    }

    private fun sync(next: MessageFrame?, nowMs: Long) {
        if (next != null) last = next
        val wanted = next != null
        if (wanted == appearance.shown) return
        if (wanted) {
            origin = nextOrigin.getAndSet(null)
            appearance.show(nowMs, if (origin != null) Motion.ZOOM_MS else Motion.ENTER_MS)
        } else {
            appearance.hide(nowMs)
        }
    }

    override fun needsPaint(): Boolean {
        val next = frame.get()
        sync(next, SystemClock.uptimeMillis())
        // Going out: the pixels stay as they are while the layer fades and slides.
        if (next == null) return false
        return painted.get() != next || next.animating
    }

    override fun lingering(nowMs: Long): Boolean {
        val next = frame.get()
        sync(next, nowMs)
        return next != null || appearance.value(nowMs) > 0f
    }

    override fun motion(nowMs: Long): CanvasLayer.LayerMotion {
        sync(frame.get(), nowMs)
        val value = appearance.value(nowMs)
        val f = last ?: return CanvasLayer.LayerMotion(value)
        if (!appearance.running(nowMs)) return CanvasLayer.LayerMotion(value)
        return when (part) {
            Part.BANNER -> {
                val l = f.banner?.layout ?: return CanvasLayer.LayerMotion(value)
                // From the nearer edge of the screen, top or bottom.
                val sign = if (l.frame.top + l.frame.height / 2 < height / 2) -1 else 1
                CanvasLayer.LayerMotion(value, dy = sign * (l.unit * appearance.slideDp(nowMs)).roundToInt())
            }
            Part.PANEL -> {
                val l = f.panel?.layout ?: return CanvasLayer.LayerMotion(value)
                val from = origin
                if (from != null && appearance.shown && !Motion.reduced) {
                    // Opened from a launcher tile: it grows out of the app's icon.
                    val z = Motion.zoom(from, l.frame, value)
                    val cx = l.frame.left + l.frame.width / 2
                    val cy = l.frame.top + l.frame.height / 2
                    return CanvasLayer.LayerMotion(value, z.dx.roundToInt(), z.dy.roundToInt(), z.scale, cx, cy)
                }
                val slide = (l.unit * appearance.slideDp(nowMs)).roundToInt()
                // From the side it stands on: the right of a landscape screen, the bottom of a portrait one.
                if (l.column != null && l.column.left == 0) {
                    CanvasLayer.LayerMotion(value, dy = slide)
                } else {
                    CanvasLayer.LayerMotion(value, dx = slide)
                }
            }
        }
    }

    /**
     * While only the banner's countdown moves, just its line along the
     * card's top edge is painted; the rest of the buffer stays as it was.
     */
    override fun dirty(): Rect? {
        clipFor = null
        val next = frame.get() ?: return null
        if (painted.get() != next) return null
        val now = SystemClock.uptimeMillis()
        if (appearance.running(now) || appearance.value(now) < 1f) return null
        val b = next.banner?.takeIf { it.countdown.running } ?: return null
        val f = b.layout.frame
        val lineHeight = ceil(BannerPlacement.COUNTDOWN_DP * b.layout.unit).toInt() + 1
        clipFor = next
        return Rect(f.left, f.top, f.right, f.top + lineHeight)
    }

    override fun paint(canvas: Canvas) {
        // A frame that changed since dirty() (a press, a new message) waits for the next
        // paint, which then draws it whole; drawn now it would only show inside the line.
        val current = clipFor ?: frame.get()
        clipFor = null
        val now = SystemClock.uptimeMillis()
        val start = SystemClock.elapsedRealtimeNanos()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        height = canvas.height
        if (current != null) {
            t = current.theme
            try {
                current.panel?.let { drawPanel(canvas, it, current.pressed, now) }
                current.banner?.let { drawBanner(canvas, it, current.pressed, now) }
            } catch (e: RuntimeException) {
                // Another app's words or pictures must not stop the video.
                Log.w(TAG, "messages: paint failed", e)
            }
        }
        painted.set(current)
        recordPaint(SystemClock.elapsedRealtimeNanos() - start, canvas)
    }

    /** Logs the first paint, then a summary every [PAINTS_PER_LOG] paints, like the dashboard. */
    private fun recordPaint(nanos: Long, canvas: Canvas) {
        paints++
        paintNanos += nanos
        slowestNanos = max(slowestNanos, nanos)
        val name = part.name.lowercase()
        if (paints == 1) {
            Log.i(TAG, "messages $name: first paint ${ms(nanos)} ms at ${canvas.width}x${canvas.height}")
        } else if (paints % PAINTS_PER_LOG == 0) {
            Log.i(TAG, "messages $name: $PAINTS_PER_LOG paints, average ${ms(paintNanos / PAINTS_PER_LOG)} ms, slowest ${ms(slowestNanos)} ms")
            paintNanos = 0L
            slowestNanos = 0L
        }
    }

    private fun ms(nanos: Long): String = "%.1f".format(nanos / 1_000_000f)

    // ------------------------------------------------------------------ banner

    private fun drawBanner(canvas: Canvas, b: BannerFrame, pressed: MessageTarget?, now: Long) {
        val l = b.layout
        val u = l.unit
        val frameRect = rectOf(l.frame)
        // A row as tall as the mini player or the thin strip is a pill, like them.
        val corner = if (l.shape == BannerShape.ROW && l.frame.height < 96f * u) l.frame.height / 2f else 28f * u
        cards.draw(canvas, frameRect, corner, t, u)
        if (pressed == MessageTarget.BannerOpen) {
            fill.color = t.pressed
            canvas.drawRoundRect(frameRect, corner, corner, fill)
        }

        val c = b.conversation
        drawAvatar(canvas, l.avatar, c.title, c.avatar, c.appIcon, t.surfaceTonal)
        val words = if (b.showText) b.preview else newMessages(c.unreadCount)
        when (l.shape) {
            BannerShape.CARD -> {
                val left = l.avatar.right + 12f * u
                val nameTop = l.avatar.top + (l.avatar.height - 41f * u) / 2f
                text.typeface = medium
                text.textSize = 20f * u
                text.color = t.onSurface
                drawLine(canvas, c.title, left, l.text.right.toFloat(), nameTop, 24f * u, false)
                text.typeface = Typeface.DEFAULT
                text.textSize = 14f * u
                text.color = t.onSurfaceVariant
                drawLine(canvas, "${c.appLabel} · now", left, l.text.right.toFloat(), nameTop + 24f * u, 17f * u, false)
                val top = l.avatar.bottom + 8f * u
                drawWords(canvas, words, b.showText, l.text.left.toFloat(), top, l.text.width, l.lines, 17f * u, 22f * u, center = false, color = t.onSurface)
            }
            BannerShape.PANEL -> {
                val pad = 16f * u
                drawIcon(canvas, Icon.CHAT, l.frame.left + pad + 8f * u, l.frame.top + 27f * u, 16f * u, t.onSurfaceVariant)
                text.typeface = Typeface.DEFAULT
                text.textSize = 14f * u
                text.color = t.onSurfaceVariant
                drawLine(canvas, "${c.appLabel} · now", l.frame.left + pad + 24f * u, l.frame.right - pad, l.frame.top + 18f * u, 18f * u, false)
                text.typeface = medium
                text.textSize = 20f * u
                text.color = t.onSurface
                drawLine(canvas, c.title, l.text.left.toFloat(), l.text.right.toFloat(), l.text.top.toFloat(), 26f * u, true)
                drawWords(canvas, words, b.showText, l.text.left.toFloat(), l.text.top + 32f * u, l.text.width, l.lines, 17f * u, 22f * u, center = true, color = t.onSurface)
            }
            BannerShape.ROW -> {
                val lineHeight = 20f * u
                val nameHeight = 24f * u
                val block = nameHeight + lineHeight * l.lines
                val top = l.text.top + (l.text.height - block) / 2f
                text.typeface = medium
                text.textSize = 18f * u
                text.color = t.onSurface
                val right = l.text.right.toFloat()
                val name = TextUtils.ellipsize(c.title, text, l.text.width * 0.7f, TextUtils.TruncateAt.END).toString()
                drawLine(canvas, name, l.text.left.toFloat(), right, top, nameHeight, false)
                val nameWidth = text.measureText(name)
                text.typeface = Typeface.DEFAULT
                text.textSize = 14f * u
                text.color = t.onSurfaceVariant
                drawLine(canvas, "${c.appLabel} · now", l.text.left + nameWidth + 8f * u, right, top + 1f * u, nameHeight, false)
                drawWords(canvas, words, b.showText, l.text.left.toFloat(), top + nameHeight, l.text.width, l.lines, 16f * u, lineHeight, center = false, color = t.onSurfaceVariant)
            }
        }

        // Read aloud (Stop while it reads) in tonal, and Reply in the accent when the app takes replies.
        val canReply = l.reply.width > 0 && l.reply.height > 0
        val readIcon = if (b.speaking) Icon.STOP else Icon.SPEAKER
        if (l.labelled) {
            val readWord = when {
                b.speaking -> "Stop"
                l.shape == BannerShape.ROW || canReply.not() -> "Read aloud"
                else -> "Read"
            }
            drawPill(canvas, l.read, readWord, readIcon, t.surfaceTonal, t.onSurface, pressed == MessageTarget.BannerRead, u, 17f)
            if (canReply) {
                // Icon only on the split-screen card, as in the design; words where there's room.
                val word = if (l.shape == BannerShape.CARD) null else "Reply"
                drawPill(canvas, l.reply, word, Icon.REPLY, t.accent, t.onAccent, pressed == MessageTarget.BannerReply, u, 17f)
            }
        } else {
            drawRound(canvas, l.read, readIcon, t.surfaceTonal, t.onSurface, pressed == MessageTarget.BannerRead, 24f * u)
            if (canReply) drawRound(canvas, l.reply, Icon.REPLY, t.accent, t.onAccent, pressed == MessageTarget.BannerReply, 24f * u)
        }

        // The countdown along the top edge: the time left, shrinking to the right.
        canvas.save()
        path.reset()
        path.addRoundRect(frameRect, corner, corner, Path.Direction.CW)
        canvas.clipPath(path)
        rect.set(frameRect.left, frameRect.top, frameRect.right, frameRect.top + BannerPlacement.COUNTDOWN_DP * u)
        fill.color = t.surfaceTonal
        canvas.drawRect(rect, fill)
        rect.right = rect.left + rect.width() * b.countdown.remainingAt(now)
        fill.color = t.onSurfaceVariant
        canvas.drawRect(rect, fill)
        canvas.restore()
    }

    private fun newMessages(count: Int): String = if (count == 1) "New message" else "$count new messages"

    /** The message's words in up to [lines] lines, or (hidden by the settings) a note in italics. */
    private fun drawWords(
        canvas: Canvas,
        words: String,
        showText: Boolean,
        left: Float,
        top: Float,
        width: Int,
        lines: Int,
        size: Float,
        lineHeight: Float,
        center: Boolean,
        color: Int,
    ) {
        text.typeface = if (showText) Typeface.DEFAULT else italic
        text.textSize = size
        text.color = if (showText) color else t.onSurfaceVariant
        if (lines <= 1) {
            drawLine(canvas, words, left, left + width, top, lineHeight, center)
            return
        }
        val layout = wrap(words, width, lines, lineHeight, if (center) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
        canvas.save()
        canvas.translate(left, top)
        layout.draw(canvas)
        canvas.restore()
    }

    // ------------------------------------------------------------------ panel

    private fun drawPanel(canvas: Canvas, p: PanelFrame, pressed: MessageTarget?, now: Long) {
        val l = p.layout
        val u = l.unit
        // A widget card like the others; it covers the music player under it.
        cards.draw(canvas, rectOf(l.frame), 28f * u, t, u)

        val view = p.view
        val backTarget = if (view is MessageView.Sending) MessageTarget.Undo else MessageTarget.Back
        drawRound(canvas, l.back, Icon.BACK, t.surfaceTonal, t.onSurface, pressed == backTarget && !p.sent && !p.sendFailed, 24f * u)
        val c = p.conversation
        l.avatar?.let { a -> if (c != null) drawAvatar(canvas, a, c.title, c.avatar, c.appIcon, t.surfaceTonal) }

        when (view) {
            is MessageView.Thread -> if (c != null) drawThread(canvas, p, c, pressed)
            is MessageView.Replies -> if (c != null) drawReplies(canvas, p, c, pressed)
            is MessageView.Sending -> if (c != null) drawSending(canvas, p, c, view.text, pressed, now)
            is MessageView.Inbox -> drawInbox(canvas, p, pressed)
        }
    }

    private fun drawTitle(canvas: Canvas, l: MessageLayout, title: String, subtitle: String, subtitleColor: Int, bars: Boolean = false) {
        val u = l.unit
        val area = l.title
        val top = area.top + (area.height - 44f * u) / 2f
        text.typeface = medium
        text.textSize = 20f * u
        text.color = t.onSurface
        drawLine(canvas, title, area.left.toFloat(), area.right.toFloat(), top, 26f * u, false)
        var left = area.left.toFloat()
        if (bars) {
            drawBars(canvas, left, top + 26f * u + 2f * u, u)
            left += 22f * u
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 14f * u
        text.color = subtitleColor
        drawLine(canvas, subtitle, left, area.right.toFloat(), top + 26f * u, 18f * u, false)
    }

    /** A small sound-level mark: the voice is reading. */
    private fun drawBars(canvas: Canvas, left: Float, top: Float, u: Float) {
        val heights = floatArrayOf(4f, 10f, 14f, 6f)
        fill.color = t.onSurface
        heights.forEachIndexed { i, h ->
            val x = left + i * 4.3f * u
            rect.set(x, top + (14f - h) / 2f * u, x + 3f * u, top + (14f + h) / 2f * u)
            canvas.drawRoundRect(rect, 1.5f * u, 1.5f * u, fill)
        }
    }

    private fun drawThread(canvas: Canvas, p: PanelFrame, c: ShownConversation, pressed: MessageTarget?) {
        val l = p.layout
        val u = l.unit
        if (p.speaking) {
            drawTitle(canvas, l, c.title, "Reading aloud · ${c.appLabel}", t.onSurface, bars = true)
        } else {
            val count = when {
                c.read -> "read"
                c.unreadCount == 1 -> "1 new message"
                else -> "${c.unreadCount} new messages"
            }
            drawTitle(canvas, l, c.title, "${c.appLabel} · $count", t.onSurfaceVariant)
        }
        l.bubbles?.let { area -> drawBubbles(canvas, area, c, u, outlineNewest = p.speaking, maxLines = 3, outgoing = null) }

        for ((target, r) in l.targets) {
            val down = pressed == target
            when (target) {
                MessageTarget.ReadAloud -> if (p.speaking) {
                    drawAction(canvas, l, r, "Stop", Icon.STOP, t.surfaceTonal, t.onSurface, down)
                } else {
                    drawAction(canvas, l, r, "Read aloud", Icon.SPEAKER, t.surfaceTonal, t.onSurface, down)
                }
                MessageTarget.Reply -> drawAction(canvas, l, r, "Reply", Icon.REPLY, t.accent, t.onAccent, down)
                MessageTarget.MarkRead -> drawAction(canvas, l, r, "Mark read", Icon.CHECK, t.surfaceTonal, t.onSurface, down)
                else -> Unit
            }
        }
    }

    /** A big button: icon over the word on a narrow panel, side by side on a wide one. */
    private fun drawAction(canvas: Canvas, l: MessageLayout, r: PixelRect, word: String, icon: Icon, bg: Int, fg: Int, down: Boolean) {
        val u = l.unit
        if (!l.stackedButtons) {
            drawPill(canvas, r, word, icon, bg, fg, down, u, 16f)
            return
        }
        val area = rectOf(r)
        val radius = 24f * u
        fill.color = bg
        canvas.drawRoundRect(area, radius, radius, fill)
        if (down) {
            fill.color = pressedOn(fg)
            canvas.drawRoundRect(area, radius, radius, fill)
        }
        val block = 24f * u + 4f * u + 18f * u
        val top = area.top + (area.height() - block) / 2f
        drawIcon(canvas, icon, area.centerX(), top + 12f * u, 24f * u, fg)
        text.typeface = medium
        text.textSize = 14f * u
        text.color = fg
        drawLine(canvas, word, area.left + 4f * u, area.right - 4f * u, top + 28f * u, 18f * u, true)
    }

    /**
     * The newest messages that fit in [area], from the bottom up: tonal
     * bubbles with up to [maxLines] lines each and the time under them, the
     * sender's name first in a group. [outgoing] adds the driver's reply in
     * the accent at the bottom.
     */
    private fun drawBubbles(
        canvas: Canvas,
        area: PixelRect,
        c: ShownConversation,
        u: Float,
        outlineNewest: Boolean,
        maxLines: Int,
        outgoing: Pair<String, String>?,
    ) {
        canvas.save()
        canvas.clipRect(rectOf(area))
        val padX = 14f * u
        val padY = 10f * u
        val maxWidth = (area.width - 18f * u).toInt().coerceAtLeast(1)
        var bottom = area.bottom.toFloat()

        if (outgoing != null) {
            val (words, status) = outgoing
            text.typeface = medium
            text.textSize = 17f * u
            text.color = t.onAccent
            val layout = wrap(words, (maxWidth - 2 * padX).toInt(), 2, 24f * u, Layout.Alignment.ALIGN_NORMAL)
            val width = min(maxWidth.toFloat(), lineWidth(layout) + 2 * padX)
            val statusHeight = 16f * u
            val height = layout.height + 2 * padY
            val top = bottom - statusHeight - 4f * u - height
            rect.set(area.right - width, top, area.right.toFloat(), top + height)
            bubblePath(rect, 18f * u, 4f * u, tailLeft = false)
            fill.color = t.accent
            canvas.drawPath(path, fill)
            canvas.save()
            canvas.translate(rect.left + padX, rect.top + padY)
            layout.draw(canvas)
            canvas.restore()
            text.typeface = Typeface.DEFAULT
            text.textSize = 13f * u
            text.color = t.onSurfaceVariant
            val statusWidth = text.measureText(status)
            drawLine(canvas, status, area.right - statusWidth, area.right.toFloat(), rect.bottom + 4f * u, statusHeight, false)
            bottom = top - 12f * u
        }

        val newest = c.bubbles.lastIndex
        for (i in c.bubbles.indices.reversed()) {
            val bubble = c.bubbles[i]
            val sender = if (c.group) bubble.sender else null
            text.typeface = Typeface.DEFAULT
            text.textSize = 17f * u
            text.color = t.onSurface
            val layout = wrap(bubble.text, (maxWidth - 2 * padX).toInt(), maxLines, 24f * u, Layout.Alignment.ALIGN_NORMAL)
            val senderHeight = if (sender != null) 18f * u else 0f
            var width = lineWidth(layout)
            if (sender != null) {
                text.typeface = semibold
                text.textSize = 13f * u
                width = max(width, min(text.measureText(sender), (maxWidth - 2 * padX)))
            }
            width = min(maxWidth.toFloat(), width + 2 * padX)
            val height = layout.height + senderHeight + 2 * padY
            val timeHeight = 16f * u
            val top = bottom - timeHeight - 4f * u - height
            if (top < area.top && i != newest) break
            rect.set(area.left.toFloat(), top, area.left + width, top + height)
            bubblePath(rect, 18f * u, 4f * u, tailLeft = true)
            fill.color = t.surfaceTonal
            canvas.drawPath(path, fill)
            if (outlineNewest && i == newest) {
                rect.inset(-3f * u, -3f * u)
                bubblePath(rect, 20f * u, 7f * u, tailLeft = true)
                stroke.color = t.onSurfaceVariant
                stroke.strokeWidth = 2f * u
                canvas.drawPath(path, stroke)
                rect.inset(3f * u, 3f * u)
            }
            if (sender != null) {
                text.typeface = semibold
                text.textSize = 13f * u
                text.color = t.onSurfaceVariant
                drawLine(canvas, sender, rect.left + padX, rect.right - padX, rect.top + padY, senderHeight, false)
            }
            text.typeface = Typeface.DEFAULT
            text.textSize = 17f * u
            text.color = t.onSurface
            canvas.save()
            canvas.translate(rect.left + padX, rect.top + padY + senderHeight)
            layout.draw(canvas)
            canvas.restore()
            text.typeface = Typeface.DEFAULT
            text.textSize = 13f * u
            text.color = t.onSurfaceVariant
            drawLine(canvas, bubble.time, area.left.toFloat(), area.right.toFloat(), rect.bottom + 4f * u, timeHeight, false)
            bottom = top - 12f * u
            if (bottom <= area.top) break
        }
        canvas.restore()
    }

    private fun drawReplies(canvas: Canvas, p: PanelFrame, c: ShownConversation, pressed: MessageTarget?) {
        val l = p.layout
        val u = l.unit
        drawTitle(canvas, l, "Reply to ${c.title}", "Tap a reply to send it", t.onSurfaceVariant)
        val names = buildList {
            if (p.suggestions.isNotEmpty()) add("Suggested by the phone")
            if (p.replies.isNotEmpty()) add("Your replies")
        }
        l.labels.forEachIndexed { i, r ->
            val name = names.getOrNull(i) ?: return@forEachIndexed
            text.typeface = Typeface.DEFAULT
            text.textSize = 14f * u
            text.color = t.onSurfaceVariant
            drawLine(canvas, name, r.left.toFloat(), r.right.toFloat(), r.top.toFloat(), r.height.toFloat(), false)
        }
        for ((target, r) in l.targets) {
            val down = pressed == target
            when (target) {
                is MessageTarget.Suggestion -> {
                    val words = p.suggestions.getOrNull(target.index) ?: continue
                    val area = rectOf(r)
                    val radius = area.height() / 2f
                    if (down) {
                        fill.color = t.pressed
                        canvas.drawRoundRect(area, radius, radius, fill)
                    }
                    stroke.color = chipOutline()
                    stroke.strokeWidth = 1f * u
                    rect.set(area.left + 0.5f * u, area.top + 0.5f * u, area.right - 0.5f * u, area.bottom - 0.5f * u)
                    canvas.drawRoundRect(rect, radius, radius, stroke)
                    text.typeface = Typeface.DEFAULT
                    text.textSize = 16f * u
                    text.color = t.onSurface
                    drawLine(canvas, words, area.left + 14f * u, area.right - 14f * u, area.top, area.height(), true)
                }
                is MessageTarget.QuickReply -> {
                    val words = p.replies.getOrNull(target.index) ?: continue
                    val area = rectOf(r)
                    val radius = 16f * u
                    fill.color = t.surfaceTonal
                    canvas.drawRoundRect(area, radius, radius, fill)
                    if (down) {
                        fill.color = t.pressed
                        canvas.drawRoundRect(area, radius, radius, fill)
                    }
                    drawIcon(canvas, Icon.SEND, area.right - 12f * u - 11f * u, area.centerY(), 22f * u, t.accent)
                    text.typeface = Typeface.DEFAULT
                    text.textSize = 17f * u
                    text.color = t.onSurface
                    drawLine(canvas, words, area.left + 16f * u, area.right - 46f * u, area.top, area.height(), false)
                }
                else -> Unit
            }
        }
    }

    private fun drawSending(canvas: Canvas, p: PanelFrame, c: ShownConversation, reply: String, pressed: MessageTarget?, now: Long) {
        val l = p.layout
        val u = l.unit
        val seconds = p.sendCountdown?.secondsLeftAt(now)?.coerceAtLeast(1) ?: 1
        drawTitle(canvas, l, c.title, c.appLabel, t.onSurfaceVariant)
        val status = when {
            p.sendFailed -> "Not sent"
            p.sent -> "Sent"
            seconds == 1 -> "Sending in 1 second"
            else -> "Sending in $seconds seconds"
        }
        val last = c.bubbles.takeLast(1)
        l.bubbles?.let { area ->
            drawBubbles(canvas, area, c.copy(bubbles = last), u, outlineNewest = false, maxLines = 2, outgoing = reply to status)
        }
        val bar = l.sendingBar ?: return
        val area = rectOf(bar)
        fill.color = t.surfaceTonal
        canvas.drawRoundRect(area, 22f * u, 22f * u, fill)
        // The back button undoes too; the pill is the other Undo target.
        val undo = l.targets.lastOrNull { it.first == MessageTarget.Undo }?.second?.takeIf { it != l.back }
        val textRight = (undo?.left?.toFloat() ?: area.right) - 12f * u
        if (p.sent || p.sendFailed) {
            val icon = if (p.sendFailed) Icon.CLOSE else Icon.CHECK
            drawIcon(canvas, icon, area.left + 16f * u + 12f * u, area.centerY(), 24f * u, if (p.sendFailed) t.error else t.onSurface)
            text.typeface = Typeface.DEFAULT
            text.textSize = 16f * u
            text.color = t.onSurface
            val words = if (p.sendFailed) "${c.appLabel} didn't take the reply" else "Sent to ${c.title}"
            drawLine(canvas, words, area.left + 52f * u, area.right - 16f * u, area.top, area.height(), false)
            return
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 16f * u
        text.color = t.onSurface
        val top = area.centerY() - 16f * u
        drawLine(canvas, "Sending to ${c.title}", area.left + 16f * u, textRight, top, 20f * u, false)
        rect.set(area.left + 16f * u, top + 26f * u, textRight, top + 30f * u)
        fill.color = track()
        canvas.drawRoundRect(rect, 2f * u, 2f * u, fill)
        rect.right = rect.left + rect.width() * (p.sendCountdown?.progressAt(now) ?: 1f)
        fill.color = t.onSurface
        canvas.drawRoundRect(rect, 2f * u, 2f * u, fill)
        // Undo stands out in the theme's inverse colours.
        if (undo != null) drawPill(canvas, undo, "Undo", Icon.CLOSE, t.onSurface, opaque(t.surface), pressed == MessageTarget.Undo, u, 16f)
    }

    private fun drawInbox(canvas: Canvas, p: PanelFrame, pressed: MessageTarget?) {
        val l = p.layout
        val u = l.unit
        val view = p.view as? MessageView.Inbox
        val unread = p.inbox.count { it.count > 0 }
        drawTitle(canvas, l, view?.label ?: "Messages", if (unread == 0) "No new messages" else "$unread unread", t.onSurfaceVariant)
        for ((target, r) in l.targets) {
            val down = pressed == target
            when (target) {
                MessageTarget.MarkAllRead -> drawPill(canvas, r, "Mark all read", Icon.CHECK_ALL, t.surfaceTonal, t.onSurface, down, u, 14f)
                is MessageTarget.Row -> {
                    val item = p.inbox.getOrNull(target.index) ?: continue
                    drawInboxRow(canvas, r, item, down, u)
                }
                else -> Unit
            }
        }
        if (p.inbox.isEmpty()) {
            val left = l.frame.left.toFloat()
            val right = l.frame.right.toFloat()
            val middle = l.frame.top + l.frame.height / 2f
            val label = view?.label
            text.typeface = Typeface.DEFAULT
            text.textSize = 18f * u
            text.color = t.onSurfaceVariant
            drawLine(canvas, "You're all caught up", left, right, middle - if (label == null) 12f * u else 24f * u, 24f * u, true)
            if (label != null) {
                // An app's own list only has what its notifications hold.
                text.textSize = 14f * u
                drawLine(canvas, "New messages from $label show up here", left, right, middle + 4f * u, 20f * u, true)
            }
        }
    }

    private fun drawInboxRow(canvas: Canvas, r: PixelRect, item: InboxItem, down: Boolean, u: Float) {
        val area = rectOf(r)
        val radius = 22f * u
        fill.color = t.surfaceTonal
        canvas.drawRoundRect(area, radius, radius, fill)
        if (down) {
            fill.color = t.pressed
            canvas.drawRoundRect(area, radius, radius, fill)
        }
        val size = (48f * u).toInt()
        val avatar = PixelRect((area.left + 14f * u).toInt(), (area.centerY() - size / 2f).toInt(), size, size)
        drawAvatar(canvas, avatar, item.title, item.avatar, item.appIcon, opaque(t.surface), ring = t.surfaceTonal)
        val left = avatar.right + 14f * u
        val right = area.right - 14f * u
        val top = area.centerY() - 22f * u
        text.typeface = Typeface.DEFAULT
        text.textSize = 13f * u
        val timeWidth = text.measureText(item.time)
        text.color = t.onSurfaceVariant
        drawLine(canvas, item.time, right - timeWidth, right, top, 22f * u, false)
        // The count pill goes right after the name.
        val countLabel = if (item.count > 9) "9+" else item.count.toString()
        text.typeface = BOLD
        text.textSize = 13f * u
        val pillWidth = max(22f * u, text.measureText(countLabel) + 14f * u)
        text.typeface = medium
        text.textSize = 17f * u
        val nameRoom = right - timeWidth - 8f * u - pillWidth - 8f * u - left
        val name = TextUtils.ellipsize(item.title, text, max(nameRoom, 0f), TextUtils.TruncateAt.END).toString()
        text.color = t.onSurface
        drawLine(canvas, name, left, left + max(nameRoom, 0f), top, 22f * u, false)
        if (item.count > 0) {
            // The same unread badge as on the rail.
            val pillLeft = left + text.measureText(name) + 8f * u
            rect.set(pillLeft, top, pillLeft + pillWidth, top + 22f * u)
            fill.color = t.error
            canvas.drawRoundRect(rect, 11f * u, 11f * u, fill)
            text.typeface = BOLD
            text.textSize = 13f * u
            text.color = t.onError
            drawLine(canvas, countLabel, rect.left, rect.right, rect.top, rect.height(), true)
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 15f * u
        text.color = t.onSurfaceVariant
        drawLine(canvas, item.preview, left, right, top + 24f * u, 20f * u, false)
    }

    // ------------------------------------------------------------------ shared pieces

    /**
     * A round picture: the conversation's own, else its initials on
     * [background], with the app's round icon on its corner, ringed in
     * [ring] (the colour behind it).
     */
    private fun drawAvatar(
        canvas: Canvas,
        r: PixelRect,
        name: String,
        avatar: Bitmap?,
        appIcon: Bitmap?,
        background: Int,
        ring: Int = opaque(t.surface),
    ) {
        val size = min(r.width, r.height).toFloat()
        val cx = r.left + r.width / 2f
        val cy = r.top + r.height / 2f
        val radius = size / 2f
        if (!drawCircleBitmap(canvas, avatar, cx, cy, radius)) {
            fill.color = background
            canvas.drawCircle(cx, cy, radius, fill)
            text.typeface = medium
            text.textSize = size * 0.36f
            text.color = t.onSurface
            drawLine(canvas, initials(name), cx - radius, cx + radius, cy - radius, size, true)
        }
        // The design's badge: 20 dp on a 44 dp avatar, poking past its corner, ringed 2 dp.
        val badge = size * 0.45f
        val bx = cx + radius - badge / 2f + size * 0.09f
        val by = cy + radius - badge / 2f + size * 0.09f
        fill.color = ring
        canvas.drawCircle(bx, by, badge / 2f, fill)
        val inner = badge / 2f - max(2f, size / 22f)
        if (!drawCircleBitmap(canvas, appIcon, bx, by, inner)) {
            fill.color = t.onSurfaceVariant
            canvas.drawCircle(bx, by, inner, fill)
            drawIcon(canvas, Icon.CHAT_FILLED, bx, by, inner * 1.2f, opaque(t.surface))
        }
    }

    private fun drawCircleBitmap(canvas: Canvas, bitmap: Bitmap?, cx: Float, cy: Float, radius: Float): Boolean {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0 || radius <= 0f) return false
        val size = radius * 2f
        val scale = max(size / bitmap.width, size / bitmap.height)
        matrix.setScale(scale, scale)
        matrix.postTranslate(cx - bitmap.width * scale / 2f, cy - bitmap.height * scale / 2f)
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(matrix)
        picture.shader = shader
        canvas.drawCircle(cx, cy, radius, picture)
        picture.shader = null
        return true
    }

    /** A pill button with [icon] and [word] side by side, or the icon alone without a word. */
    private fun drawPill(canvas: Canvas, r: PixelRect, word: String?, icon: Icon, bg: Int, fg: Int, down: Boolean, u: Float, size: Float) {
        val area = rectOf(r)
        val radius = area.height() / 2f
        fill.color = bg
        canvas.drawRoundRect(area, radius, radius, fill)
        if (down) {
            fill.color = pressedOn(fg)
            canvas.drawRoundRect(area, radius, radius, fill)
        }
        if (word == null) {
            drawIcon(canvas, icon, area.centerX(), area.centerY(), 24f * u, fg)
            return
        }
        text.typeface = medium
        text.textSize = size * u
        text.color = fg
        val iconSize = 22f * u
        val gap = 6f * u
        val room = area.width() - 2 * 8f * u - iconSize - gap
        val shown = TextUtils.ellipsize(word, text, max(room, 0f), TextUtils.TruncateAt.END).toString()
        val width = iconSize + gap + text.measureText(shown)
        val left = area.centerX() - width / 2f
        drawIcon(canvas, icon, left + iconSize / 2f, area.centerY(), iconSize, fg)
        drawLine(canvas, shown, left + iconSize + gap, area.right, area.top, area.height(), false)
    }

    private fun drawRound(canvas: Canvas, r: PixelRect, icon: Icon, bg: Int, fg: Int, down: Boolean, iconSize: Float) {
        val cx = r.left + r.width / 2f
        val cy = r.top + r.height / 2f
        val radius = min(r.width, r.height) / 2f
        fill.color = bg
        canvas.drawCircle(cx, cy, radius, fill)
        if (down) {
            fill.color = pressedOn(fg)
            canvas.drawCircle(cx, cy, radius, fill)
        }
        drawIcon(canvas, icon, cx, cy, iconSize, fg)
    }

    /** The pressed overlay on a button whose icon and words are [fg]: 12% of it (8% on cards). */
    private fun pressedOn(fg: Int): Int = if (fg == t.onSurface) t.pressed else (fg and 0x00FFFFFF) or 0x1F000000

    /** Suggestion chips' outline: the variant text colour, faint. */
    private fun chipOutline(): Int = (t.onSurfaceVariant and 0x00FFFFFF) or 0x66000000

    /** The undo bar's empty track, on its tonal bar. */
    private fun track(): Int = (t.onSurface and 0x00FFFFFF) or 0x29000000

    /** A rounded bubble with one sharp-ish corner at the bottom, on the left for others and the right for the driver. */
    private fun bubblePath(r: RectF, radius: Float, tail: Float, tailLeft: Boolean) {
        val radii = if (tailLeft) {
            floatArrayOf(radius, radius, radius, radius, radius, radius, tail, tail)
        } else {
            floatArrayOf(radius, radius, radius, radius, tail, tail, radius, radius)
        }
        path.reset()
        path.addRoundRect(r, radii, Path.Direction.CW)
    }

    private fun wrap(value: String, width: Int, maxLines: Int, lineHeight: Float, align: Layout.Alignment): StaticLayout {
        val paint = TextPaint(text)
        val spacing = lineHeight - paint.fontMetrics.let { it.descent - it.ascent }
        return StaticLayout.Builder.obtain(value, 0, value.length, paint, width.coerceAtLeast(1))
            .setAlignment(align)
            .setMaxLines(maxLines.coerceAtLeast(1))
            .setEllipsize(TextUtils.TruncateAt.END)
            .setLineSpacing(spacing.coerceAtLeast(0f), 1f)
            .setIncludePad(false)
            .build()
    }

    private fun lineWidth(layout: StaticLayout): Float {
        var widest = 0f
        for (i in 0 until layout.lineCount) widest = max(widest, layout.getLineWidth(i))
        return widest
    }

    /** One line of text, ellipsized to fit between [left] and [right], centred vertically in [height]. */
    private fun drawLine(canvas: Canvas, value: String, left: Float, right: Float, top: Float, height: Float, center: Boolean) {
        val width = right - left
        if (width <= 0f || value.isEmpty()) return
        val shown = TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString()
        val metrics = text.fontMetrics
        val baseline = top + (height - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
        val x = if (center) left + (width - text.measureText(shown)) / 2f else left
        canvas.drawText(shown, x, baseline, text)
    }

    private fun drawIcon(canvas: Canvas, icon: Icon, cx: Float, cy: Float, size: Float, color: Int) {
        val scale = size / ICON_UNITS
        canvas.save()
        canvas.translate(cx - size / 2f, cy - size / 2f)
        canvas.scale(scale, scale)
        val paint = if (icon.filled) iconFill else iconStroke
        paint.color = color
        if (!icon.filled) paint.strokeWidth = ICON_STROKE
        canvas.drawPath(icon.path, paint)
        canvas.restore()
    }

    private fun rectOf(r: PixelRect) = RectF(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())

    /** The message icons, as 24x24 vector paths (the same shapes as the design mockups). */
    private enum class Icon(data: String, val filled: Boolean) {
        SPEAKER("M4 9v6h4l5 4V5L8 9zM16.5 8.5a5 5 0 0 1 0 7M19 6a9 9 0 0 1 0 12", filled = false),
        REPLY("M10 8L4 13l6 5M4 13h10a6 6 0 0 1 6 6", filled = false),
        CHECK("M5 12.5l4.5 4.5L19 7.5", filled = false),
        CHECK_ALL("M2.5 12.5l4.5 4.5 9.5-9.5M12 16.5l.5.5 9-9.5", filled = false),
        BACK("M15 5l-7 7 7 7", filled = false),
        CLOSE("M6.5 6.5l11 11M17.5 6.5l-11 11", filled = false),
        SEND("M4.5 12L19.5 5l-4 14.5-3.5-6zM12 13.5l7.5-8.5", filled = false),
        STOP("M6.5 8a1.5 1.5 0 0 1 1.5 -1.5h8a1.5 1.5 0 0 1 1.5 1.5v8a1.5 1.5 0 0 1 -1.5 1.5H8a1.5 1.5 0 0 1 -1.5 -1.5z", filled = true),
        CHAT(
            "M5 4.5h14a1.5 1.5 0 0 1 1.5 1.5v9.5a1.5 1.5 0 0 1 -1.5 1.5H10l-5 4v-4H5a1.5 1.5 0 0 1 -1.5 -1.5V6A1.5 1.5 0 0 1 5 4.5z",
            filled = false,
        ),
        CHAT_FILLED(
            "M5 4.5h14a1.5 1.5 0 0 1 1.5 1.5v9.5a1.5 1.5 0 0 1 -1.5 1.5H10l-5 4v-4H5a1.5 1.5 0 0 1 -1.5 -1.5V6A1.5 1.5 0 0 1 5 4.5z",
            filled = true,
        ),
        ;

        val path: Path = PathParser.createPathFromPathData(data)
    }

    private companion object {
        const val TAG = "rustauto"
        const val PAINTS_PER_LOG = 60
        const val ICON_UNITS = 24f
        const val ICON_STROKE = 2f

        val BOLD: Typeface = Typeface.create(Typeface.DEFAULT, 700, false)

        /** [color] without its transparency, for rings and words that sit on top of a card. */
        fun opaque(color: Int): Int = color or 0xFF000000.toInt()
    }
}
