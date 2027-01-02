package ca.gureet.rustauto.messages

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.format.DateFormat
import android.util.Log
import ca.gureet.rustauto.LogNames
import ca.gureet.rustauto.compositor.PixelRect
import ca.gureet.rustauto.dashboard.DashboardLayout
import ca.gureet.rustauto.dashboard.PlayerPosition
import ca.gureet.rustauto.dashboard.TouchMapping
import ca.gureet.rustauto.projection.SceneScreen
import ca.gureet.rustauto.theme.AppDetails
import ca.gureet.rustauto.theme.CarTheme
import kotlin.math.roundToInt

/**
 * Milestone 6: messages on the car screen, as Android Auto shows them.
 *
 * Watches messaging apps' notifications ([NotificationFeed],
 * [MessagingReader]) and keeps the unread conversations ([MessageInbox]).
 * A new message pops up a banner in the music player's place for
 * [BANNER_MS] ([BannerPlacement]); tapping it opens the conversation in a
 * panel beside the map and reads it aloud ([MessageSpeaker]). From there the
 * driver can reply with a suggested or saved quick reply (sent through the
 * app's own reply action after a few seconds to undo) or mark it read. The
 * rail's messages button lists the unread conversations, and a messaging
 * app's tile in the launcher lists that app's ([openApp]).
 *
 * The scene lays the dashboard out through [place], which shares the
 * player's spot with the banner, and gives this screen the first go at
 * every finger that isn't on the rail.
 *
 * Main thread only.
 */
class MessageScreen(
    private val context: Context,
    private val apps: AppDetails,
    /** Hands what to draw to the banner's and the panel's painters ([MessagePainter.show]). */
    private val paint: (MessageFrame?) -> Unit,
    /** Something changed; [relayout] is true when the banner or the panel came or went. */
    private val onChanged: (relayout: Boolean) -> Unit,
    /** The panel is opening: close whatever it replaces (the media screen). */
    private val onOpening: () -> Unit,
    /** The panel fills the screen instead of standing beside the map (a setting). */
    private val fullScreen: Boolean = false,
) : NotificationFeed.Watcher, SceneScreen {
    private val main = Handler(Looper.getMainLooper())
    private val reader = MessagingReader(context, apps)
    private val inbox = MessageInbox()
    private val reads = HashMap<String, ReadConversation>()
    private var speaker: MessageSpeaker? = null
    private var started = false

    private var dashboard: DashboardLayout? = null

    // The banner.
    private var bannerKey: String? = null
    private var bannerElapsed = 0L
    private var bannerTicked = 0L
    private var bannerRunning = true
    private var bannerLayout: BannerLayout? = null

    // The panel.
    private var view: MessageView? = null
    private var fromInbox = false
    /** The list a conversation was opened from, which Back returns to. */
    private var lastInbox: MessageView.Inbox = MessageView.Inbox()
    /** What the panel shows, kept even if the app takes the notification down meanwhile. */
    private var open: ReadConversation? = null
    private var panelLayout: MessageLayout? = null
    private var sendStarted = 0L
    private var sent = false
    private var sendFailed = false

    // The finger.
    private var pressed: MessagePress? = null
    private var pressedBanner = false

    private val bannerTick = object : Runnable {
        override fun run() {
            if (bannerKey == null) return
            advanceBanner(SystemClock.uptimeMillis())
            if (bannerElapsed >= BANNER_MS) {
                hideBanner()
                return
            }
            // The painter moves the line every frame; this only checks for the end.
            main.postDelayed(this, BANNER_STEP_MS)
        }
    }

    /** Asks Android to reconnect the listener a few times while it isn't connected. */
    private val rebindTick = object : Runnable {
        var tries = 0

        override fun run() {
            if (!started || NotificationFeed.connected) return
            if (tries++ >= REBIND_TRIES) {
                Log.w(TAG, "messages: the notification listener is still not connected; turn rustauto's notification access off and on")
                return
            }
            NotificationFeed.rebind(context)
            main.postDelayed(this, REBIND_MS)
        }
    }

    private val sendTick = object : Runnable {
        override fun run() {
            val sending = view as? MessageView.Sending ?: return
            val elapsed = SystemClock.uptimeMillis() - sendStarted
            when {
                sent || sendFailed -> close(toInbox = fromInbox)
                elapsed >= UNDO_MS -> {
                    send(sending)
                    main.postDelayed(this, SENT_MS)
                }
                // The painter moves the bar every frame; this only sends at the end.
                else -> main.postDelayed(this, UNDO_MS - elapsed)
            }
        }
    }

    /** The panel is open. */
    val isOpen: Boolean get() = view != null

    /** A banner is showing in the music player's place (the player shrinks beside it). */
    val bannerShowing: Boolean get() = view == null && bannerKey != null && bannerLayout != null

    /** Unread conversations, for the rail's badge. */
    val unreadCount: Int get() = inbox.unread.size

    /** Unread conversations per messaging app, for the launcher's badges. */
    val unreadByApp: Map<String, Int> get() = inbox.unreadByApp

    /**
     * The messaging app for the rail's messages button: the one with the
     * newest unread message, else the newest message, else the only
     * messaging app seen so far. Null draws the generic icon.
     */
    val railApp: String?
        get() = inbox.unread.firstOrNull()?.packageName
            ?: inbox.latest?.packageName
            ?: MessageSettings.seenApps(context).singleOrNull()

    /** Day or night colours, set by the scene before it renders. */
    override var theme: CarTheme = CarTheme.NIGHT

    /** What the panel takes from the map (for the car app's visible area), or null while it's closed. */
    val covered: PixelRect? get() = panelLayout?.covered

    fun start() {
        if (started) return
        started = true
        speaker = MessageSpeaker(
            context,
            onChange = { render() },
            onFinished = { key -> readToEnd(key) },
        )
        NotificationFeed.watch(this)
        val connected = NotificationFeed.connected
        Log.i(TAG, "messages: watching notifications, listener ${if (connected) "connected" else "not connected"}")
        seed(NotificationFeed.active(), NotificationFeed.ranking())
        if (!connected) {
            rebindTick.tries = 0
            main.post(rebindTick)
        }
    }

    override fun stop() {
        (view as? MessageView.Sending)?.let { if (!sent && !sendFailed) send(it) }
        started = false
        NotificationFeed.unwatch(this)
        main.removeCallbacks(bannerTick)
        main.removeCallbacks(sendTick)
        main.removeCallbacks(rebindTick)
        speaker?.shutdown()
        speaker = null
        bannerKey = null
        bannerLayout = null
        view = null
        open = null
        panelLayout = null
        pressed = null
        inbox.clear()
        reads.clear()
        paint(null)
    }

    // ------------------------------------------------------------------ notifications

    override fun onConnected(active: List<StatusBarNotification>, ranking: NotificationListenerService.RankingMap?) {
        if (!started) return
        seed(active, ranking)
    }

    private fun seed(active: List<StatusBarNotification>, ranking: NotificationListenerService.RankingMap?) {
        val muted = MessageSettings.mutedApps(context)
        val messaging = active.filter { MessagingReader.isMessaging(it, context.packageName) }
        val found = messaging.filter { it.packageName !in muted }.mapNotNull { reader.read(it, ranking) }
        found.forEach { reads[it.conversation.key] = it }
        inbox.seed(found.map { it.conversation })
        Log.i(
            TAG,
            "messages: ${active.size} notifications on the phone, ${messaging.size} from messaging apps, " +
                "${inbox.unread.size} unread conversations",
        )
        onChanged(false)
    }

    override fun onPosted(sbn: StatusBarNotification, ranking: NotificationListenerService.RankingMap?) {
        if (!started) return
        if (sbn.packageName in MessageSettings.mutedApps(context)) {
            Log.i(TAG, "messages: ${LogNames.app(sbn.packageName)} is turned off in the settings")
            if (reads.remove(sbn.key) != null) onRemoved(sbn.key)
            return
        }
        val read = reader.read(sbn, ranking) ?: return
        val c = read.conversation
        reads[c.key] = read
        val fresh = inbox.update(c)
        if (open?.conversation?.key == c.key && view !is MessageView.Sending) open = read
        Log.i(TAG, "messages: ${if (fresh) "new message" else "update"} from ${LogNames.app(c.packageName)}, ${c.unread.size} unread")
        if (!fresh) {
            relayoutPanel()
            onChanged(false)
            return
        }
        val panelOnIt = view?.key == c.key
        when {
            view != null -> Log.i(TAG, "messages: no banner while the message panel is open")
            !MessageSettings.banners(context) -> Log.i(TAG, "messages: banners are off in the settings")
            else -> showBanner(c.key)
        }
        val busy = speaker?.speaking != null || view is MessageView.Sending || (view != null && !panelOnIt)
        if (MessageSettings.readOnArrival(context) && !busy) readAloud(c.key)
        relayoutPanel()
        onChanged(false)
    }

    override fun onRemoved(key: String) {
        if (!started) return
        reads.remove(key)
        inbox.remove(key)
        // Read or dismissed on the phone.
        if (bannerKey == key) hideBanner()
        relayoutPanel()
        onChanged(false)
    }

    // ------------------------------------------------------------------ layout

    /**
     * Lays out the banner and the panel over the dashboard [base] (with the
     * mini player in [corner] when there is one), or over the full-screen
     * media app in [mediaArea]. Returns the dashboard to draw: [base], or
     * with the player rearranged to make room for the banner.
     */
    fun place(base: DashboardLayout, corner: PlayerPosition, mediaArea: PixelRect?): DashboardLayout {
        dashboard = base
        relayoutPanel()
        val key = bannerKey
        if (key == null || view != null) {
            setBanner(null)
            return base
        }
        val canReply = reads[key]?.conversation?.canReply ?: true
        if (mediaArea != null) {
            setBanner(BannerPlacement.overMedia(mediaArea, base.density, base.uiScale, canReply))
            return base
        }
        val (shown, banner) = BannerPlacement.place(base, corner, canReply)
        setBanner(banner)
        return shown
    }

    private fun setBanner(next: BannerLayout?) {
        if (next != bannerLayout && pressedBanner) cancel()
        bannerLayout = next
    }

    private fun relayoutPanel() {
        val v = view
        val d = dashboard
        if (v == null || d == null) {
            panelLayout = null
            return
        }
        val c = open?.conversation
        val next = MessageLayout.compute(
            d,
            v,
            suggestions = if (v is MessageView.Replies) c?.suggestions?.size ?: 0 else 0,
            replies = if (v is MessageView.Replies) quickReplies().size else 0,
            rows = if (v is MessageView.Inbox) rows(v).size else 0,
            canMarkRead = if (v is MessageView.Inbox) rows(v).any { inbox.isUnread(it.key) } else c?.canMarkRead == true,
            canReply = c?.canReply ?: true,
            fullScreen = fullScreen,
        )
        if (next != panelLayout && !pressedBanner) pressed = null
        panelLayout = next
    }

    private fun quickReplies(): List<String> = MessageSettings.quickReplies(context)

    /** The conversations [list] shows: all the unread ones, or one app's. */
    private fun rows(list: MessageView.Inbox): List<Conversation> =
        list.app?.let { inbox.from(it) } ?: inbox.unread

    // ------------------------------------------------------------------ the banner

    private fun showBanner(key: String) {
        val now = SystemClock.uptimeMillis()
        bannerKey = key
        bannerElapsed = 0L
        bannerTicked = now
        bannerRunning = true
        main.removeCallbacks(bannerTick)
        main.postDelayed(bannerTick, BANNER_STEP_MS)
        // A new conversation's banner may differ (no Reply), so lay it out again.
        onChanged(true)
    }

    private fun hideBanner() {
        if (bannerKey == null) return
        main.removeCallbacks(bannerTick)
        bannerKey = null
        if (pressedBanner) cancel()
        bannerLayout = null
        onChanged(true)
    }

    /**
     * Counts the banner's time up to [now], if it was running, and whether it
     * runs from here: not while the driver touches it or listens to it.
     * Called before each paint, so a pause starts where the line is.
     */
    private fun advanceBanner(now: Long) {
        if (bannerRunning) bannerElapsed += (now - bannerTicked).coerceAtLeast(0L)
        bannerTicked = now
        bannerRunning = !bannerHeld()
    }

    private fun bannerHeld(): Boolean = pressedBanner && pressed != null || (bannerKey != null && speaker?.speaking == bannerKey)

    // ------------------------------------------------------------------ the panel

    /** The rail's messages button: the unread conversations, or closes the panel. */
    fun toggleInbox() {
        if (view != null) close(toInbox = false) else openInbox()
    }

    private fun openInbox() {
        Log.i(TAG, "messages: inbox, ${inbox.unread.size} unread")
        fromInbox = false
        show(MessageView.Inbox(), null)
    }

    /**
     * A messaging app's tile in the launcher: [packageName]'s conversations
     * still on the phone (unread first), titled [label].
     */
    fun openApp(packageName: String, label: String) {
        val list = MessageView.Inbox(packageName, label)
        val rows = rows(list)
        Log.i(TAG, "messages: ${LogNames.app(packageName)} from the launcher, ${rows.size} conversations, ${rows.count { inbox.isUnread(it.key) }} unread")
        fromInbox = false
        show(list, null)
    }

    private fun openThread(key: String, readNow: Boolean) {
        val read = reads[key] ?: open?.takeIf { it.conversation.key == key } ?: return
        if (bannerKey != null) hideBannerQuietly()
        show(MessageView.Thread(key), read)
        Log.i(TAG, "messages: opened a conversation from ${LogNames.app(read.conversation.packageName)}")
        if (readNow) readAloud(key)
    }

    /** Hides the banner as the panel opens: the panel's relayout covers both. */
    private fun hideBannerQuietly() {
        main.removeCallbacks(bannerTick)
        bannerKey = null
        bannerLayout = null
    }

    private fun show(next: MessageView, conversation: ReadConversation?) {
        val wasOpen = view != null
        if (next is MessageView.Inbox) lastInbox = next
        if (!wasOpen) onOpening()
        if (bannerKey != null) hideBannerQuietly()
        view = next
        open = conversation
        relayoutPanel()
        onChanged(true)
    }

    /**
     * Closes the panel, or goes back to the unread list when [toInbox] and
     * there's still something in it. A reply waiting to go is sent: only
     * Undo stops it.
     */
    fun close(toInbox: Boolean = false) {
        val current = view ?: return
        main.removeCallbacks(sendTick)
        if (current is MessageView.Sending && !sent && !sendFailed) send(current)
        val speaking = speaker?.speaking
        if (speaking != null && speaking == open?.conversation?.key) speaker?.stop()
        fromInbox = false
        // An app's list stays open even when it's empty: it's where the driver went.
        val back = lastInbox
        if (toInbox && (back.app != null || rows(back).isNotEmpty())) {
            show(back, null)
            return
        }
        view = null
        open = null
        panelLayout = null
        pressed = null
        onChanged(true)
    }

    // ------------------------------------------------------------------ actions

    private fun readAloud(key: String) {
        val c = (reads[key] ?: open?.takeIf { it.conversation.key == key })?.conversation ?: return
        val words = SpokenText.build(c)
        if (words.isEmpty()) return
        speaker?.speak(key, words)
    }

    /** Read to the end: the driver heard it, so it's read, as on Android Auto. */
    private fun readToEnd(key: String) {
        Log.i(TAG, "messages: read aloud to the end, marking read")
        markRead(key)
        if (bannerKey == key) hideBanner()
        render()
    }

    private fun markRead(key: String) {
        val read = reads[key] ?: open?.takeIf { it.conversation.key == key }
        if (read != null && read.conversation.canMarkRead && !read.actions.markRead(context)) {
            Log.w(TAG, "messages: ${LogNames.app(read.conversation.packageName)} refused mark as read")
        }
        inbox.markRead(key)
        onChanged(false)
    }

    private fun startSending(key: String, text: String) {
        val read = open ?: reads[key] ?: return
        speaker?.stop()
        view = MessageView.Sending(key, text)
        open = read
        sendStarted = SystemClock.uptimeMillis()
        sent = false
        sendFailed = false
        relayoutPanel()
        main.removeCallbacks(sendTick)
        main.postDelayed(sendTick, UNDO_MS)
        render()
    }

    private fun send(sending: MessageView.Sending) {
        val read = open ?: return
        // The newest actions: the app may have reposted since the panel opened.
        val actions = reads[sending.key]?.actions ?: read.actions
        if (actions.sendReply(context, sending.text)) {
            sent = true
            Log.i(TAG, "messages: reply sent to ${LogNames.app(read.conversation.packageName)}")
            markRead(sending.key)
        } else {
            sendFailed = true
            Log.w(TAG, "messages: ${LogNames.app(read.conversation.packageName)} didn't take the reply")
        }
        render()
    }

    private fun undo() {
        val sending = view as? MessageView.Sending ?: return
        if (sent || sendFailed) return
        main.removeCallbacks(sendTick)
        Log.i(TAG, "messages: reply undone")
        view = MessageView.Replies(sending.key)
        relayoutPanel()
        render()
    }

    private fun tap(press: MessagePress) {
        val target = press.target
        Log.i(TAG, "messages: tap ${describe(target)}")
        val key = press.key
        when (target) {
            MessageTarget.BannerOpen -> key?.let { openThread(it, readNow = true) }
            MessageTarget.BannerRead -> key?.let { k ->
                if (speaker?.speaking == k) speaker?.stop() else readAloud(k)
            }
            MessageTarget.BannerReply -> key?.let { k ->
                val read = reads[k]?.takeIf { it.conversation.canReply } ?: return
                show(MessageView.Replies(k), read)
            }
            MessageTarget.Back -> when (view) {
                is MessageView.Replies -> if (key != null) show(MessageView.Thread(key), open)
                is MessageView.Thread -> close(toInbox = fromInbox)
                else -> close(toInbox = false)
            }
            MessageTarget.ReadAloud -> if (key != null) {
                if (speaker?.speaking == key) speaker?.stop() else readAloud(key)
            }
            MessageTarget.Reply -> if (key != null && open?.conversation?.canReply == true) {
                speaker?.stop()
                show(MessageView.Replies(key), open)
            }
            MessageTarget.MarkRead -> if (key != null) {
                if (speaker?.speaking == key) speaker?.stop()
                markRead(key)
                close(toInbox = fromInbox)
            }
            is MessageTarget.Suggestion, is MessageTarget.QuickReply ->
                if (key != null && key == view?.key && press.words != null) startSending(key, press.words)
            MessageTarget.Undo -> undo()
            is MessageTarget.Row -> {
                // Gone if the app took the conversation down under the finger.
                if (view !is MessageView.Inbox || key == null || key !in reads) return
                fromInbox = true
                // An unread conversation is read out as it opens, as from the banner.
                openThread(key, readNow = inbox.isUnread(key))
            }
            MessageTarget.MarkAllRead -> {
                val list = view as? MessageView.Inbox ?: return
                speaker?.stop()
                rows(list).filter { inbox.isUnread(it.key) }.forEach { markRead(it.key) }
                if (list.app == null) {
                    close(toInbox = false)
                } else {
                    // An app's list stays, its conversations now read.
                    relayoutPanel()
                    onChanged(false)
                }
            }
            MessageTarget.Panel -> Unit
        }
    }

    private fun describe(target: MessageTarget): String = when (target) {
        is MessageTarget.Suggestion -> "suggestion ${target.index + 1}"
        is MessageTarget.QuickReply -> "quick reply ${target.index + 1}"
        is MessageTarget.Row -> "conversation ${target.index + 1}"
        else -> target.toString().replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase()
    }

    // ------------------------------------------------------------------ touch

    /** A finger went down at ([x], [y]). Returns false if it's not on the banner or the panel. */
    override fun press(x: Int, y: Int, timeMs: Long): Boolean {
        val slop = slop()
        val shown = bannerKey?.takeIf { view == null }
        val onBanner = bannerLayout?.takeIf { shown != null }?.hitTest(x, y, slop)
        if (shown != null && onBanner != null) {
            pressed = MessagePress.onBanner(onBanner, shown)
            pressedBanner = true
            render()
            return true
        }
        val onPanel = panelLayout?.hitTest(x, y, slop) ?: return false
        val v = view
        pressed = MessagePress.onPanel(
            onPanel,
            v,
            rows = if (v is MessageView.Inbox) rows(v) else emptyList(),
            suggestions = open?.conversation?.suggestions.orEmpty(),
            replies = quickReplies(),
        )
        pressedBanner = false
        render()
        return true
    }

    /** The finger that [press] took moved or came up. */
    override fun onTouch(action: Int, x: Int, y: Int, timeMs: Long) {
        val down = pressed ?: return
        val here = if (pressedBanner) bannerLayout?.hitTest(x, y, slop()) else panelLayout?.hitTest(x, y, slop())
        when (action) {
            TouchMapping.ACTION_DRAG -> if (here != down.target) {
                // Slid off: nothing happens on release, as on a phone.
                pressed = null
                render()
            }
            TouchMapping.ACTION_RELEASE -> {
                pressed = null
                render()
                if (here == down.target) tap(down)
            }
        }
    }

    override fun cancel() {
        if (pressed == null) return
        pressed = null
        render()
    }

    private fun slop(): Int {
        val d = dashboard ?: return 0
        return d.px(DashboardLayout.TOUCH_SLOP_DP).roundToInt()
    }

    // ------------------------------------------------------------------ drawing

    /** Hands the painter what to draw now. */
    override fun render() {
        if (!started) return
        val speaking = speaker?.speaking
        val now = SystemClock.uptimeMillis()
        if (bannerKey != null) advanceBanner(now)
        val banner = bannerLayout?.let { layout ->
            val key = bannerKey ?: return@let null
            val read = reads[key] ?: return@let null
            BannerFrame(
                layout = layout,
                conversation = shown(read),
                preview = read.conversation.preview,
                countdown = Countdown(BANNER_MS, bannerElapsed, bannerTicked, bannerRunning),
                showText = MessageSettings.showText(context),
                speaking = speaking == key,
            )
        }
        val panel = panelFrame(speaking)
        paint(if (banner == null && panel == null) null else MessageFrame(banner, panel, pressed?.target, theme))
    }

    private fun panelFrame(speaking: String?): PanelFrame? {
        val v = view ?: return null
        val layout = panelLayout ?: return null
        val read = open
        return PanelFrame(
            layout = layout,
            view = v,
            conversation = read?.let { shown(it) },
            inbox = if (v is MessageView.Inbox) rows(v).map { inboxItem(it) } else emptyList(),
            suggestions = if (v is MessageView.Replies) read?.conversation?.suggestions.orEmpty() else emptyList(),
            replies = if (v is MessageView.Replies) quickReplies() else emptyList(),
            speaking = read != null && speaking == read.conversation.key,
            sendCountdown = if (v is MessageView.Sending) {
                Countdown(UNDO_MS, 0L, sendStarted, running = !sent && !sendFailed)
            } else {
                null
            },
            sent = sent && v is MessageView.Sending,
            sendFailed = sendFailed && v is MessageView.Sending,
        )
    }

    private fun shown(read: ReadConversation): ShownConversation {
        val c = read.conversation
        val unread = c.unread.ifEmpty { c.messages.filter { !it.fromMe }.takeLast(1) }
        return ShownConversation(
            key = c.key,
            title = c.title,
            appLabel = c.appLabel,
            group = c.group,
            bubbles = unread.takeLast(MAX_BUBBLES).map { BubbleItem(it.sender, it.text, timeLabel(it.timeMs)) },
            avatar = read.avatar,
            appIcon = apps.badge(c.packageName),
            read = inbox.unread.none { it.key == c.key },
        )
    }

    private fun inboxItem(c: Conversation): InboxItem {
        val read = reads[c.key]
        val last = c.messages.lastOrNull()
        return InboxItem(
            title = c.title,
            // A conversation the owner answered last shows their own words.
            preview = c.preview.ifEmpty { last?.let { if (it.fromMe) "You: ${it.text}" else it.text }.orEmpty() },
            time = (c.newestUnreadMs ?: last?.timeMs)?.let { timeLabel(it) }.orEmpty(),
            count = if (inbox.isUnread(c.key)) c.unread.size else 0,
            avatar = read?.avatar,
            appIcon = apps.badge(c.packageName),
        )
    }

    /** "now", "5 min", or the time of day for anything older than an hour. */
    private fun timeLabel(timeMs: Long): String {
        val ago = System.currentTimeMillis() - timeMs
        return when {
            ago < MINUTE_MS -> "now"
            ago < HOUR_MS -> "${ago / MINUTE_MS} min"
            else -> {
                val pattern = if (DateFormat.is24HourFormat(context)) "H:mm" else "h:mm a"
                DateFormat.format(pattern, timeMs).toString()
            }
        }
    }

    companion object {
        private const val TAG = "rustauto"

        /** How long a banner stays, not counting while it's touched or read aloud. */
        const val BANNER_MS = 8_000L
        /** How often the banner checks whether its time is up. */
        private const val BANNER_STEP_MS = 250L

        /** How long the driver has to undo a reply. */
        const val UNDO_MS = 3_000L

        /** How long "Sent" shows before the panel closes. */
        private const val SENT_MS = 1_500L

        private const val REBIND_TRIES = 4
        private const val REBIND_MS = 15_000L

        /** At most this many messages are kept for the panel (it shows the newest that fit). */
        private const val MAX_BUBBLES = 6

        private const val MINUTE_MS = 60_000L
        private const val HOUR_MS = 3_600_000L
    }
}
