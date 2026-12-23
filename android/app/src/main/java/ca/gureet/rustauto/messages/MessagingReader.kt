package ca.gureet.rustauto.messages

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import ca.gureet.rustauto.LogNames
import kotlin.math.max
import kotlin.math.roundToInt

/** A messaging app's reply and mark-as-read actions for one conversation. */
class ConversationActions(
    private val reply: NotificationCompat.Action?,
    private val markRead: NotificationCompat.Action?,
) {
    /**
     * Sends [text] through the app's reply action, filling in its
     * `RemoteInput` the way Android Auto does after a voice reply. Returns
     * false if the app has taken the action back.
     */
    fun sendReply(context: Context, text: String): Boolean {
        val reply = reply ?: return false
        val inputs = reply.remoteInputs ?: return false
        val input = inputs.firstOrNull { it.allowFreeFormInput } ?: inputs.firstOrNull() ?: return false
        val intent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        val results = Bundle().apply { putCharSequence(input.resultKey, text) }
        RemoteInput.addResultsToIntent(arrayOf(input), intent, results)
        RemoteInput.setResultsSource(intent, RemoteInput.SOURCE_FREE_FORM_INPUT)
        return send(reply.actionIntent, context, intent)
    }

    /** Fires the app's mark-as-read action, if it has one. */
    fun markRead(context: Context): Boolean {
        val action = markRead ?: return false
        return send(action.actionIntent, context, null)
    }

    private fun send(pending: PendingIntent?, context: Context, fillIn: Intent?): Boolean {
        if (pending == null) return false
        return try {
            pending.send(context, 0, fillIn)
            true
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "messages: the app cancelled its action", e)
            false
        }
    }

    private companion object {
        const val TAG = "rustauto"
    }
}

/** Everything rustauto keeps about one messaging notification. */
class ReadConversation(
    val conversation: Conversation,
    val actions: ConversationActions,
    /** The conversation's picture (the notification's large icon, or the sender's), if it has one. */
    val avatar: Bitmap?,
)

/**
 * Reads messaging apps' notifications the way Android Auto does: a
 * notification counts when it has a `MessagingStyle` with at least one
 * message from someone else. Its reply action (`SEMANTIC_ACTION_REPLY`, or
 * failing that any action with a free-form `RemoteInput`) and mark-as-read
 * action (`SEMANTIC_ACTION_MARK_AS_READ`, usually invisible) are used when
 * they're there. Unlike Android Auto, a conversation without a reply action
 * still shows, without Reply. Group summaries, rustauto's own notifications
 * and everything else are left out.
 *
 * Message text is only held in memory for the session; nothing is saved.
 */
class MessagingReader(private val context: Context) {
    private val labels = HashMap<String, String>()
    private val icons = HashMap<String, Bitmap?>()

    /** Parses [sbn], or null when it isn't a conversation rustauto can show. */
    fun read(sbn: StatusBarNotification, ranking: NotificationListenerService.RankingMap?): ReadConversation? {
        if (!isMessaging(sbn, context.packageName)) return null
        val notification = sbn.notification
        return try {
            parse(sbn, notification, ranking)
        } catch (e: RuntimeException) {
            // Another app's notification must never take the session down.
            Log.w(TAG, "messages: couldn't read a notification from ${LogNames.app(sbn.packageName)}", e)
            null
        }
    }

    private fun parse(
        sbn: StatusBarNotification,
        notification: Notification,
        ranking: NotificationListenerService.RankingMap?,
    ): ReadConversation? {
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            ?: return skipped(sbn, "no MessagingStyle")
        val actions = allActions(notification)
        val reply = actions.firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY && takesText(it) }
            ?: actions.firstOrNull { takesText(it) }
        if (reply == null) {
            // Signal and Molly leave it out while locked, when notifications hide messages, and for message
            // requests. Android Auto would skip the conversation; rustauto shows it and reads it, without Reply.
            Log.i(TAG, "messages: ${LogNames.app(sbn.packageName)} gave no reply action (${actions.size} actions), so no Reply")
        }
        val markRead = actions.firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }

        val ownerKey = style.user.key
        val ownerName = style.user.name?.toString()
        val messages = style.messages.mapNotNull { message ->
            val person = message.person
            val fromMe = person == null ||
                (ownerKey != null && person.key == ownerKey) ||
                (ownerKey == null && person.key == null && ownerName != null && person.name?.toString() == ownerName)
            val text = message.text?.toString()?.trim().orEmpty().ifEmpty {
                // A picture or file with no words.
                if (message.dataMimeType?.startsWith("image/") == true) PHOTO else return@mapNotNull null
            }
            ChatMessage(
                sender = if (fromMe) null else person.name?.toString()?.ifBlank { null } ?: UNKNOWN,
                text = text,
                timeMs = message.timestamp,
            )
        }
        if (messages.none { !it.fromMe }) return skipped(sbn, "no messages from anyone else (${style.messages.size} messages)")

        val group = style.isGroupConversation
        val title = style.conversationTitle?.toString()?.ifBlank { null }
            ?: messages.lastOrNull { !it.fromMe }?.sender
            ?: notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: appLabel(sbn.packageName)

        val conversation = Conversation(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = appLabel(sbn.packageName),
            title = title,
            group = group,
            messages = messages,
            canMarkRead = markRead != null,
            canReply = reply != null,
            suggestions = reply?.let { suggestions(sbn.key, it, ranking) }.orEmpty(),
        )
        val avatar = loadAvatar(notification, style, group)
        return ReadConversation(conversation, ConversationActions(reply, markRead), avatar)
    }

    private fun skipped(sbn: StatusBarNotification, why: String): ReadConversation? {
        Log.i(TAG, "messages: skipped a notification from ${LogNames.app(sbn.packageName)}: $why")
        return null
    }

    private fun allActions(notification: Notification): List<NotificationCompat.Action> {
        val visible = (0 until NotificationCompat.getActionCount(notification))
            .mapNotNull { NotificationCompat.getAction(notification, it) }
        return visible + NotificationCompat.getInvisibleActions(notification)
    }

    private fun takesText(action: NotificationCompat.Action): Boolean =
        action.actionIntent != null && action.remoteInputs?.any { it.allowFreeFormInput } == true

    /** Android's smart replies for the notification, then the reply's own choices, without repeats. */
    private fun suggestions(
        key: String,
        reply: NotificationCompat.Action,
        rankingMap: NotificationListenerService.RankingMap?,
    ): List<String> {
        val found = LinkedHashSet<String>()
        if (rankingMap != null) {
            val ranking = NotificationListenerService.Ranking()
            if (rankingMap.getRanking(key, ranking)) {
                ranking.smartReplies.forEach { found += it.toString().trim() }
            }
        }
        reply.remoteInputs?.forEach { input -> input.choices?.forEach { found += it.toString().trim() } }
        return found.filter { it.isNotEmpty() }.take(MAX_SUGGESTIONS)
    }

    /** The conversation's picture: the large icon, else (one to one) the sender's own picture. */
    private fun loadAvatar(notification: Notification, style: NotificationCompat.MessagingStyle, group: Boolean): Bitmap? {
        val drawable = try {
            notification.getLargeIcon()?.loadDrawable(context)
                ?: if (!group) style.messages.lastOrNull { it.person?.icon != null }?.person?.icon?.loadDrawable(context) else null
        } catch (e: RuntimeException) {
            Log.w(TAG, "messages: couldn't load a conversation picture", e)
            null
        }
        return drawable?.let { toBitmap(it) }
    }

    /** [drawable] as a software bitmap at most [size] pixels on its longer side. */
    private fun toBitmap(drawable: Drawable, size: Int = AVATAR_PX): Bitmap? {
        if (drawable is BitmapDrawable) {
            val source = drawable.bitmap ?: return null
            return scaleDown(source, size)
        }
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: size
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: size
        val scale = size.toFloat() / max(w, h)
        val bw = (w * minOf(scale, 1f)).roundToInt().coerceAtLeast(1)
        val bh = (h * minOf(scale, 1f)).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, bw, bh)
        drawable.draw(canvas)
        return bitmap
    }

    private fun scaleDown(source: Bitmap, size: Int): Bitmap? {
        // The car screen is painted in software, which can't draw hardware bitmaps.
        val soft = if (source.config == Bitmap.Config.HARDWARE) source.copy(Bitmap.Config.ARGB_8888, false) ?: return null else source
        val largest = max(soft.width, soft.height)
        if (largest <= size) return soft
        val scale = size.toFloat() / largest
        return Bitmap.createScaledBitmap(
            soft,
            (soft.width * scale).roundToInt().coerceAtLeast(1),
            (soft.height * scale).roundToInt().coerceAtLeast(1),
            true,
        )
    }

    /** The app's icon, small, for the badge on a conversation's picture; cached per package. */
    fun appIcon(packageName: String): Bitmap? {
        if (icons.containsKey(packageName)) return icons[packageName]
        val icon = try {
            toBitmap(context.packageManager.getApplicationIcon(packageName), ICON_PX)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        } catch (e: RuntimeException) {
            Log.w(TAG, "messages: couldn't load ${LogNames.app(packageName)}'s icon", e)
            null
        }
        icons[packageName] = icon
        return icon
    }

    /** The app's name, such as "Signal", cached per package. */
    fun appLabel(packageName: String): String = labels.getOrPut(packageName) {
        try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    companion object {
        /** A cheap first check, before parsing: is [sbn] a messaging notification from an app other than [ownPackage]? */
        fun isMessaging(sbn: StatusBarNotification, ownPackage: String): Boolean {
            if (sbn.packageName == ownPackage) return false
            val notification = sbn.notification ?: return false
            if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return false
            val template = notification.extras?.getString(Notification.EXTRA_TEMPLATE) ?: return false
            return template.endsWith("MessagingStyle")
        }

        /**
         * What [sbn] is, for the logs: its template, category, whether it's
         * a group summary or ongoing, and its actions (title, what they're
         * for, whether they take text). Never the message text.
         */
        fun describe(sbn: StatusBarNotification): String = try {
            val n = sbn.notification
            val template = n.extras?.getString(Notification.EXTRA_TEMPLATE)?.substringAfterLast('$') ?: "none"
            val flags = buildList {
                if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) add("group summary")
                if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) add("ongoing")
            }
            fun action(a: NotificationCompat.Action): String {
                val purpose = when (a.semanticAction) {
                    NotificationCompat.Action.SEMANTIC_ACTION_REPLY -> "reply"
                    NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ -> "mark read"
                    NotificationCompat.Action.SEMANTIC_ACTION_NONE -> null
                    else -> "semantic ${a.semanticAction}"
                }
                val input = a.remoteInputs?.let { inputs ->
                    if (inputs.any { it.allowFreeFormInput }) "takes text" else "choices only"
                }
                return listOfNotNull("action", purpose, input).joinToString(" ")
            }
            val visible = (0 until NotificationCompat.getActionCount(n)).mapNotNull { NotificationCompat.getAction(n, it) }
            val invisible = NotificationCompat.getInvisibleActions(n)
            listOfNotNull(
                "template $template",
                "category ${n.category ?: "none"}",
                flags.takeIf { it.isNotEmpty() }?.joinToString(", "),
                "actions [${visible.joinToString("; ") { action(it) }}]",
                invisible.takeIf { it.isNotEmpty() }?.let { list -> "invisible [${list.joinToString("; ") { action(it) }}]" },
            ).joinToString(", ")
        } catch (e: RuntimeException) {
            "unreadable (${e.javaClass.simpleName})"
        }

        private const val TAG = "rustauto"
        private const val PHOTO = "Sent a photo"
        private const val UNKNOWN = "Someone"
        private const val MAX_SUGGESTIONS = 3

        /** Conversation pictures are kept at most this big. */
        const val AVATAR_PX = 160

        /** App icons for the badge are kept this big. */
        const val ICON_PX = 64
    }
}
