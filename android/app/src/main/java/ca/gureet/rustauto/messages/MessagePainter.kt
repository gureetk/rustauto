package ca.gureet.rustauto.messages

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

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

/** Everything rustauto's message layer shows at one moment. */
data class MessageFrame(
    val banner: BannerFrame?,
    val panel: PanelFrame?,
    /** What's under the driver's finger. */
    val pressed: MessageTarget?,
) {
    /** A countdown is running: paint every frame so it moves smoothly. */
    val animating: Boolean
        get() = banner?.countdown?.running == true || panel?.sendCountdown?.running == true
}

/**
 * Paints Milestone 6's message banner and panel in their own layer over the
 * dashboard, in the dashboard's style: dark cards with 12 dp corners, white
 * buttons for the main action, blue for what's happening (the countdown,
 * reading aloud, the unread count). Nothing is drawn over the rail.
 *
 * Painted on the compositor's GL thread, only when the frame changes.
 */
class MessagePainter : CanvasLayer.Painter {
    private val frame = AtomicReference<MessageFrame?>(null)
    private val painted = AtomicReference<MessageFrame?>(null)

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
    private val italic = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)

    /** Sets what to paint next. Any thread. */
    fun show(next: MessageFrame?) {
        frame.set(next)
    }

    override fun needsPaint(): Boolean {
        val next = frame.get()
        return painted.get() != next || next?.animating == true
    }

    override fun paint(canvas: Canvas) {
        val current = frame.get()
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (current != null) {
            val now = SystemClock.uptimeMillis()
            try {
                current.panel?.let { drawPanel(canvas, it, current.pressed, now) }
                current.banner?.let { drawBanner(canvas, it, current.pressed, now) }
            } catch (e: RuntimeException) {
                // Another app's words or pictures must not stop the video.
                Log.w(TAG, "messages: paint failed", e)
            }
        }
        painted.set(current)
    }

    // ------------------------------------------------------------------ banner

    private fun drawBanner(canvas: Canvas, b: BannerFrame, pressed: MessageTarget?, now: Long) {
        val l = b.layout
        val u = l.unit
        val frameRect = rectOf(l.frame)
        val corner = when (l.shape) {
            BannerShape.ROW -> if (l.frame.height > 100 * u) 12f * u else 16f * u
            else -> 12f * u
        }
        val background = when (l.shape) {
            BannerShape.CARD -> CARD_RAISED
            BannerShape.PANEL -> PANEL
            BannerShape.ROW -> CARD
        }
        fill.color = background
        if (l.shape != BannerShape.PANEL) fill.setShadowLayer(12f * u, 0f, 2f * u, SHADOW_STRONG)
        canvas.drawRoundRect(frameRect, corner, corner, fill)
        fill.clearShadowLayer()
        if (pressed == MessageTarget.BannerOpen) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(frameRect, corner, corner, fill)
        }

        val c = b.conversation
        drawAvatar(canvas, l.avatar, c.title, c.avatar, c.appIcon, background)
        val words = if (b.showText) b.preview else newMessages(c.unreadCount)
        when (l.shape) {
            BannerShape.CARD -> {
                val left = l.avatar.right + 12f * u
                val nameTop = l.avatar.top + (l.avatar.height - 38f * u) / 2f
                text.typeface = Typeface.DEFAULT_BOLD
                text.textSize = 17f * u
                text.color = Color.WHITE
                drawLine(canvas, c.title, left, l.text.right.toFloat(), nameTop, 22f * u, false)
                text.typeface = Typeface.DEFAULT
                text.textSize = 13f * u
                text.color = SECONDARY
                drawLine(canvas, "${c.appLabel} · now", left, l.text.right.toFloat(), nameTop + 22f * u, 16f * u, false)
                val top = l.avatar.bottom + 10f * u
                drawWords(canvas, words, b.showText, l.text.left.toFloat(), top, l.text.width, l.lines, 16f * u, 22f * u, center = false)
            }
            BannerShape.PANEL -> {
                val pad = 16f * u
                drawIcon(canvas, Icon.CHAT, l.frame.left + pad + 8f * u, l.frame.top + 27f * u, 16f * u, SECONDARY)
                text.typeface = Typeface.DEFAULT
                text.textSize = 14f * u
                text.color = SECONDARY
                drawLine(canvas, "${c.appLabel} · now", l.frame.left + pad + 24f * u, l.frame.right - pad, l.frame.top + 18f * u, 18f * u, false)
                text.typeface = Typeface.DEFAULT_BOLD
                text.textSize = 20f * u
                text.color = Color.WHITE
                drawLine(canvas, c.title, l.text.left.toFloat(), l.text.right.toFloat(), l.text.top.toFloat(), 26f * u, true)
                drawWords(canvas, words, b.showText, l.text.left.toFloat(), l.text.top + 32f * u, l.text.width, l.lines, 16f * u, 22f * u, center = true)
            }
            BannerShape.ROW -> {
                val lineHeight = 22f * u
                val nameHeight = 24f * u
                val block = nameHeight + 2f * u + lineHeight * l.lines
                val top = l.text.top + (l.text.height - block) / 2f
                text.typeface = Typeface.DEFAULT_BOLD
                text.textSize = 18f * u
                text.color = Color.WHITE
                val right = l.text.right.toFloat()
                val name = TextUtils.ellipsize(c.title, text, l.text.width * 0.7f, TextUtils.TruncateAt.END).toString()
                drawLine(canvas, name, l.text.left.toFloat(), right, top, nameHeight, false)
                val nameWidth = text.measureText(name)
                text.typeface = Typeface.DEFAULT
                text.textSize = 14f * u
                text.color = SECONDARY
                drawLine(canvas, "${c.appLabel} · now", l.text.left + nameWidth + 8f * u, right, top + 2f * u, nameHeight, false)
                drawWords(canvas, words, b.showText, l.text.left.toFloat(), top + nameHeight + 2f * u, l.text.width, l.lines, 16f * u, lineHeight, center = false)
            }
        }

        // Read aloud (Stop while it reads) and Reply, when the app takes replies.
        val primary = l.shape == BannerShape.PANEL
        val canReply = l.reply.width > 0 && l.reply.height > 0
        val readIcon = if (b.speaking) Icon.STOP else Icon.SPEAKER
        if (l.labelled) {
            val readBg = if (primary) Color.WHITE else if (l.shape == BannerShape.CARD) BUTTON_ON_CARD else BUTTON
            val readFg = if (primary) DARK else Color.WHITE
            val readWord = when {
                b.speaking -> "Stop"
                l.shape == BannerShape.ROW || canReply.not() -> "Read aloud"
                else -> "Read"
            }
            drawPill(canvas, l.read, readWord, readIcon, readBg, readFg, pressed == MessageTarget.BannerRead, u, if (primary) 16f else 15f)
            val replyBg = if (l.shape == BannerShape.CARD) BUTTON_ON_CARD else BUTTON
            if (canReply) {
                drawPill(canvas, l.reply, "Reply", Icon.REPLY, replyBg, Color.WHITE, pressed == MessageTarget.BannerReply, u, if (primary) 16f else 15f)
            }
        } else {
            drawRound(canvas, l.read, readIcon, BUTTON, Color.WHITE, pressed == MessageTarget.BannerRead, 24f * u)
            if (canReply) drawRound(canvas, l.reply, Icon.REPLY, BUTTON, Color.WHITE, pressed == MessageTarget.BannerReply, 24f * u)
        }

        // The countdown along the bottom edge.
        canvas.save()
        path.reset()
        path.addRoundRect(frameRect, corner, corner, Path.Direction.CW)
        canvas.clipPath(path)
        val barHeight = 3f * u
        rect.set(frameRect.left, frameRect.bottom - barHeight, frameRect.right, frameRect.bottom)
        fill.color = TRACK_DARK
        canvas.drawRect(rect, fill)
        rect.right = rect.left + rect.width() * b.countdown.remainingAt(now)
        fill.color = ACCENT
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
    ) {
        text.typeface = if (showText) Typeface.DEFAULT else italic
        text.textSize = size
        text.color = if (showText) BODY else SECONDARY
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
        l.column?.let { column ->
            fill.color = COLUMN
            canvas.drawRect(rectOf(column), fill)
        }
        val frameRect = rectOf(l.frame)
        val corner = 12f * u
        fill.color = PANEL
        if (l.column == null) fill.setShadowLayer(4f * u, 0f, 1f * u, SHADOW)
        canvas.drawRoundRect(frameRect, corner, corner, fill)
        fill.clearShadowLayer()

        val view = p.view
        val backTarget = if (view is MessageView.Sending) MessageTarget.Undo else MessageTarget.Back
        drawRound(canvas, l.back, Icon.BACK, BUTTON, Color.WHITE, pressed == backTarget && !p.sent && !p.sendFailed, 24f * u)
        val c = p.conversation
        l.avatar?.let { a -> if (c != null) drawAvatar(canvas, a, c.title, c.avatar, c.appIcon, PANEL) }

        when (view) {
            is MessageView.Thread -> if (c != null) drawThread(canvas, p, c, pressed)
            is MessageView.Replies -> if (c != null) drawReplies(canvas, p, c, pressed)
            is MessageView.Sending -> if (c != null) drawSending(canvas, p, c, view.text, pressed, now)
            MessageView.Inbox -> drawInbox(canvas, p, pressed)
        }
    }

    private fun drawTitle(canvas: Canvas, l: MessageLayout, title: String, subtitle: String, subtitleColor: Int, bars: Boolean = false) {
        val u = l.unit
        val area = l.title
        val top = area.top + (area.height - 44f * u) / 2f
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 20f * u
        text.color = Color.WHITE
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
        fill.color = ACCENT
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
            drawTitle(canvas, l, c.title, "Reading aloud · ${c.appLabel}", ACCENT, bars = true)
        } else {
            val count = when {
                c.read -> "read"
                c.unreadCount == 1 -> "1 new message"
                else -> "${c.unreadCount} new messages"
            }
            drawTitle(canvas, l, c.title, "${c.appLabel} · $count", SECONDARY)
        }
        l.bubbles?.let { area -> drawBubbles(canvas, area, c, u, outlineNewest = p.speaking, maxLines = 3, outgoing = null) }

        for ((target, r) in l.targets) {
            val down = pressed == target
            when (target) {
                MessageTarget.ReadAloud -> if (p.speaking) {
                    drawAction(canvas, l, r, "Stop", Icon.STOP, Color.WHITE, DARK, down)
                } else {
                    drawAction(canvas, l, r, "Read aloud", Icon.SPEAKER, Color.WHITE, DARK, down)
                }
                MessageTarget.Reply -> drawAction(canvas, l, r, "Reply", Icon.REPLY, BUTTON, Color.WHITE, down)
                MessageTarget.MarkRead -> drawAction(canvas, l, r, "Mark read", Icon.CHECK, BUTTON, Color.WHITE, down)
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
        fill.color = bg
        canvas.drawRoundRect(area, 16f * u, 16f * u, fill)
        if (down) {
            fill.color = if (bg == Color.WHITE) PRESSED_DARK else PRESSED_LIGHT
            canvas.drawRoundRect(area, 16f * u, 16f * u, fill)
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
     * The newest messages that fit in [area], from the bottom up: grey
     * bubbles with up to [maxLines] lines each and the time under them, the
     * sender's name first in a group. [outgoing] adds the driver's reply in
     * blue at the bottom.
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
            text.color = DARK
            val layout = wrap(words, (maxWidth - 2 * padX).toInt(), 2, 24f * u, Layout.Alignment.ALIGN_NORMAL)
            val width = min(maxWidth.toFloat(), lineWidth(layout) + 2 * padX)
            val statusHeight = 16f * u
            val height = layout.height + 2 * padY
            val top = bottom - statusHeight - 4f * u - height
            rect.set(area.right - width, top, area.right.toFloat(), top + height)
            bubblePath(rect, 18f * u, 4f * u, tailLeft = false)
            fill.color = ACCENT
            canvas.drawPath(path, fill)
            canvas.save()
            canvas.translate(rect.left + padX, rect.top + padY)
            layout.draw(canvas)
            canvas.restore()
            text.typeface = Typeface.DEFAULT
            text.textSize = 13f * u
            text.color = SECONDARY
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
            text.color = Color.WHITE
            val layout = wrap(bubble.text, (maxWidth - 2 * padX).toInt(), maxLines, 24f * u, Layout.Alignment.ALIGN_NORMAL)
            val senderHeight = if (sender != null) 18f * u else 0f
            var width = lineWidth(layout)
            if (sender != null) {
                text.typeface = Typeface.DEFAULT_BOLD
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
            fill.color = BUTTON
            canvas.drawPath(path, fill)
            if (outlineNewest && i == newest) {
                rect.inset(-3f * u, -3f * u)
                bubblePath(rect, 20f * u, 7f * u, tailLeft = true)
                stroke.color = ACCENT
                stroke.strokeWidth = 2f * u
                canvas.drawPath(path, stroke)
                rect.inset(3f * u, 3f * u)
            }
            if (sender != null) {
                text.typeface = Typeface.DEFAULT_BOLD
                text.textSize = 13f * u
                text.color = ACCENT
                drawLine(canvas, sender, rect.left + padX, rect.right - padX, rect.top + padY, senderHeight, false)
            }
            text.typeface = Typeface.DEFAULT
            text.textSize = 17f * u
            text.color = Color.WHITE
            canvas.save()
            canvas.translate(rect.left + padX, rect.top + padY + senderHeight)
            layout.draw(canvas)
            canvas.restore()
            text.typeface = Typeface.DEFAULT
            text.textSize = 13f * u
            text.color = TERTIARY
            drawLine(canvas, bubble.time, area.left.toFloat(), area.right.toFloat(), rect.bottom + 4f * u, timeHeight, false)
            bottom = top - 12f * u
            if (bottom <= area.top) break
        }
        canvas.restore()
    }

    private fun drawReplies(canvas: Canvas, p: PanelFrame, c: ShownConversation, pressed: MessageTarget?) {
        val l = p.layout
        val u = l.unit
        drawTitle(canvas, l, "Reply to ${c.title}", "Tap a reply to send it", SECONDARY)
        val names = buildList {
            if (p.suggestions.isNotEmpty()) add("Suggested by the phone")
            if (p.replies.isNotEmpty()) add("Your replies")
        }
        l.labels.forEachIndexed { i, r ->
            val name = names.getOrNull(i) ?: return@forEachIndexed
            text.typeface = Typeface.DEFAULT
            text.textSize = 14f * u
            text.color = TERTIARY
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
                        fill.color = PRESSED_LIGHT
                        canvas.drawRoundRect(area, radius, radius, fill)
                    }
                    stroke.color = OUTLINE
                    stroke.strokeWidth = 1f * u
                    rect.set(area.left + 0.5f * u, area.top + 0.5f * u, area.right - 0.5f * u, area.bottom - 0.5f * u)
                    canvas.drawRoundRect(rect, radius, radius, stroke)
                    text.typeface = Typeface.DEFAULT
                    text.textSize = 16f * u
                    text.color = Color.WHITE
                    drawLine(canvas, words, area.left + 14f * u, area.right - 14f * u, area.top, area.height(), true)
                }
                is MessageTarget.QuickReply -> {
                    val words = p.replies.getOrNull(target.index) ?: continue
                    val area = rectOf(r)
                    fill.color = BUTTON
                    canvas.drawRoundRect(area, 12f * u, 12f * u, fill)
                    if (down) {
                        fill.color = PRESSED_LIGHT
                        canvas.drawRoundRect(area, 12f * u, 12f * u, fill)
                    }
                    drawIcon(canvas, Icon.SEND, area.right - 12f * u - 11f * u, area.centerY(), 22f * u, ACCENT)
                    text.typeface = Typeface.DEFAULT
                    text.textSize = 17f * u
                    text.color = Color.WHITE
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
        drawTitle(canvas, l, c.title, c.appLabel, SECONDARY)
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
        fill.color = BUTTON
        canvas.drawRoundRect(area, 16f * u, 16f * u, fill)
        // The back button undoes too; the pill is the other Undo target.
        val undo = l.targets.lastOrNull { it.first == MessageTarget.Undo }?.second?.takeIf { it != l.back }
        val textRight = (undo?.left?.toFloat() ?: area.right) - 12f * u
        if (p.sent || p.sendFailed) {
            val icon = if (p.sendFailed) Icon.CLOSE else Icon.CHECK
            drawIcon(canvas, icon, area.left + 16f * u + 12f * u, area.centerY(), 24f * u, if (p.sendFailed) ERROR else ACCENT)
            text.typeface = Typeface.DEFAULT
            text.textSize = 16f * u
            text.color = Color.WHITE
            val words = if (p.sendFailed) "${c.appLabel} didn't take the reply" else "Sent to ${c.title}"
            drawLine(canvas, words, area.left + 52f * u, area.right - 16f * u, area.top, area.height(), false)
            return
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 16f * u
        text.color = Color.WHITE
        val top = area.centerY() - 16f * u
        drawLine(canvas, "Sending to ${c.title}", area.left + 16f * u, textRight, top, 20f * u, false)
        rect.set(area.left + 16f * u, top + 26f * u, textRight, top + 30f * u)
        fill.color = TRACK
        canvas.drawRoundRect(rect, 2f * u, 2f * u, fill)
        rect.right = rect.left + rect.width() * (p.sendCountdown?.progressAt(now) ?: 1f)
        fill.color = ACCENT
        canvas.drawRoundRect(rect, 2f * u, 2f * u, fill)
        if (undo != null) drawPill(canvas, undo, "Undo", Icon.CLOSE, Color.WHITE, DARK, pressed == MessageTarget.Undo, u, 16f)
    }

    private fun drawInbox(canvas: Canvas, p: PanelFrame, pressed: MessageTarget?) {
        val l = p.layout
        val u = l.unit
        val count = p.inbox.size
        drawTitle(canvas, l, "Messages", if (count == 0) "No new messages" else "$count unread", SECONDARY)
        for ((target, r) in l.targets) {
            val down = pressed == target
            when (target) {
                MessageTarget.MarkAllRead -> drawPill(canvas, r, "Mark all read", Icon.CHECK_ALL, BUTTON, Color.WHITE, down, u, 14f)
                is MessageTarget.Row -> {
                    val item = p.inbox.getOrNull(target.index) ?: continue
                    drawInboxRow(canvas, r, item, down, u)
                }
                else -> Unit
            }
        }
        if (count == 0) {
            text.typeface = Typeface.DEFAULT
            text.textSize = 18f * u
            text.color = SECONDARY
            drawLine(canvas, "You're all caught up", l.frame.left.toFloat(), l.frame.right.toFloat(), l.frame.top + l.frame.height / 2f - 12f * u, 24f * u, true)
        }
    }

    private fun drawInboxRow(canvas: Canvas, r: PixelRect, item: InboxItem, down: Boolean, u: Float) {
        val area = rectOf(r)
        fill.color = BUTTON
        canvas.drawRoundRect(area, 12f * u, 12f * u, fill)
        if (down) {
            fill.color = PRESSED_LIGHT
            canvas.drawRoundRect(area, 12f * u, 12f * u, fill)
        }
        val size = (48f * u).toInt()
        val avatar = PixelRect((area.left + 14f * u).toInt(), (area.centerY() - size / 2f).toInt(), size, size)
        drawAvatar(canvas, avatar, item.title, item.avatar, item.appIcon, BUTTON)
        val left = avatar.right + 14f * u
        val right = area.right - 14f * u
        val top = area.centerY() - 22f * u
        text.typeface = Typeface.DEFAULT
        text.textSize = 13f * u
        val timeWidth = text.measureText(item.time)
        text.color = TERTIARY
        drawLine(canvas, item.time, right - timeWidth, right, top, 22f * u, false)
        // The count pill goes right after the name.
        val countLabel = if (item.count > 9) "9+" else item.count.toString()
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 13f * u
        val pillWidth = max(22f * u, text.measureText(countLabel) + 14f * u)
        text.textSize = 17f * u
        val nameRoom = right - timeWidth - 8f * u - pillWidth - 8f * u - left
        val name = TextUtils.ellipsize(item.title, text, max(nameRoom, 0f), TextUtils.TruncateAt.END).toString()
        text.color = Color.WHITE
        drawLine(canvas, name, left, left + max(nameRoom, 0f), top, 22f * u, false)
        if (item.count > 0) {
            val pillLeft = left + text.measureText(name) + 8f * u
            rect.set(pillLeft, top, pillLeft + pillWidth, top + 22f * u)
            fill.color = ACCENT
            canvas.drawRoundRect(rect, 11f * u, 11f * u, fill)
            text.textSize = 13f * u
            text.color = DARK
            drawLine(canvas, countLabel, rect.left, rect.right, rect.top, rect.height(), true)
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 15f * u
        text.color = SECONDARY
        drawLine(canvas, item.preview, left, right, top + 24f * u, 20f * u, false)
    }

    // ------------------------------------------------------------------ shared pieces

    /**
     * A round picture: the conversation's own, else its first letter on a
     * colour picked from the name, with the app's icon in a small circle on
     * its corner, ringed in [ring] (the colour behind it).
     */
    private fun drawAvatar(canvas: Canvas, r: PixelRect, name: String, avatar: Bitmap?, appIcon: Bitmap?, ring: Int) {
        val size = min(r.width, r.height).toFloat()
        val cx = r.left + r.width / 2f
        val cy = r.top + r.height / 2f
        val radius = size / 2f
        if (!drawCircleBitmap(canvas, avatar, cx, cy, radius)) {
            fill.color = avatarColour(name)
            canvas.drawCircle(cx, cy, radius, fill)
            text.typeface = medium
            text.textSize = size * 0.42f
            text.color = Color.WHITE
            val initial = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
            drawLine(canvas, initial, cx - radius, cx + radius, cy - radius, size, true)
        }
        val badge = size * 0.42f
        val bx = cx + radius - badge / 2f + size * 0.06f
        val by = cy + radius - badge / 2f + size * 0.06f
        fill.color = ring
        canvas.drawCircle(bx, by, badge / 2f, fill)
        val inner = badge / 2f - max(2f, size / 24f)
        if (!drawCircleBitmap(canvas, appIcon, bx, by, inner)) {
            fill.color = ACCENT_DEEP
            canvas.drawCircle(bx, by, inner, fill)
            drawIcon(canvas, Icon.CHAT_FILLED, bx, by, inner * 1.25f, Color.WHITE)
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

    private fun drawPill(canvas: Canvas, r: PixelRect, word: String, icon: Icon, bg: Int, fg: Int, down: Boolean, u: Float, size: Float) {
        val area = rectOf(r)
        val radius = area.height() / 2f
        fill.color = bg
        canvas.drawRoundRect(area, radius, radius, fill)
        if (down) {
            fill.color = if (bg == Color.WHITE) PRESSED_DARK else PRESSED_LIGHT
            canvas.drawRoundRect(area, radius, radius, fill)
        }
        text.typeface = medium
        text.textSize = size * u
        text.color = fg
        val iconSize = 20f * u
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
            fill.color = PRESSED_LIGHT
            canvas.drawCircle(cx, cy, radius, fill)
        }
        drawIcon(canvas, icon, cx, cy, iconSize, fg)
    }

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
        SPEAKER("M4 9.5v5h3.5L12 18.5v-13L7.5 9.5zM15.5 9a4.2 4.2 0 0 1 0 6M18.2 6.5a8 8 0 0 1 0 11", filled = false),
        REPLY("M10 7.5L5 12l5 4.5M5.5 12H14a5 5 0 0 1 5 5v1.5", filled = false),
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
        const val ICON_UNITS = 24f
        const val ICON_STROKE = 2f

        val COLUMN = Color.rgb(16, 18, 21)
        val PANEL = Color.rgb(28, 30, 34)
        val CARD = Color.rgb(32, 33, 36)
        val CARD_RAISED = Color.rgb(42, 44, 49)
        val BUTTON = Color.rgb(44, 47, 53)
        val BUTTON_ON_CARD = Color.rgb(58, 61, 67)
        val TRACK = Color.rgb(60, 64, 67)
        val TRACK_DARK = Color.rgb(46, 48, 52)
        val OUTLINE = Color.rgb(95, 99, 104)
        val BODY = Color.rgb(232, 234, 237)
        val SECONDARY = Color.rgb(189, 193, 198)
        val TERTIARY = Color.rgb(154, 160, 166)
        val ACCENT = Color.rgb(138, 180, 248)
        val ACCENT_DEEP = Color.rgb(58, 118, 240)
        val ERROR = Color.rgb(242, 139, 130)
        val DARK = Color.rgb(32, 33, 36)
        val SHADOW = Color.argb(110, 0, 0, 0)
        val SHADOW_STRONG = Color.argb(150, 0, 0, 0)
        val PRESSED_LIGHT = Color.argb(48, 255, 255, 255)
        val PRESSED_DARK = Color.argb(56, 0, 0, 0)

        /** Muted colours for pictureless conversations, picked by name so each keeps its own. */
        val AVATAR_COLOURS = intArrayOf(
            Color.rgb(142, 90, 200),
            Color.rgb(194, 90, 46),
            Color.rgb(46, 125, 154),
            Color.rgb(63, 127, 58),
            Color.rgb(176, 70, 110),
            Color.rgb(92, 107, 192),
        )

        fun avatarColour(name: String): Int = AVATAR_COLOURS[Math.floorMod(name.hashCode(), AVATAR_COLOURS.size)]
    }
}
