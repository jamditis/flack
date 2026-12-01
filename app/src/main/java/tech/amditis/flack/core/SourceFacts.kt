package tech.amditis.flack.core

/**
 * What the Android parser observed about one source notification.
 *
 * This type has no Android imports so the eligibility and routing rules can be
 * tested on the JVM. Message content lives only in memory.
 */
data class SourceFacts(
    val packageName: String,
    val userId: Int,
    val notificationKey: String,
    val isGroupSummary: Boolean,
    /** Null when the notification has no readable message format. */
    val conversation: Conversation?,
    val replyActions: List<ReplyActionFacts>,
    /** An allowlisted key can rule out a top-level guess but cannot identify a thread. */
    val hasThreadMarker: Boolean = false,
    /** A thread timestamp that predates the incoming message, used to select Slack's original thread action. */
    val hasThreadEvidence: Boolean = false,
    /** The shape of the notification's shortcut ID. With the group flag, it shows a one-to-one DM. */
    val conversationId: ConversationIdShape = ConversationIdShape.MISSING,
)

data class Conversation(
    /** The title Slack shows, for context only. Never a routing key. */
    val title: String?,
    /** True for group conversations and channels. Null when Slack did not say. */
    val isGroup: Boolean?,
    val messages: List<Message>,
)

data class Message(
    val senderName: String?,
    /** True when Slack marks the message as sent by the phone's user. */
    val fromSelf: Boolean,
    val text: String,
    val timestampMillis: Long,
)

data class ReplyActionFacts(
    /** The package that created the action's PendingIntent. */
    val creatorPackage: String?,
    val creatorUid: Int?,
    val sourceUid: Int?,
    /** RemoteInput result keys that accept free-form text. */
    val freeFormResultKeys: List<String>,
    val showsUserInterface: Boolean,
    /** True when the PendingIntent is immutable, so it cannot take reply text. */
    val isImmutable: Boolean,
    /** Action UI label, never a sender or conversation label. Memory only until sanitized. */
    val title: String? = null,
    val semanticAction: Int = 0,
    val allowGeneratedReplies: Boolean = false,
    /** All input names, including choice-only inputs. Kept out of reports unless known static values. */
    val resultKeys: List<String> = freeFormResultKeys,
    /** Actual PendingIntent kind, kept separate from the action's default-true UI hint. */
    val launchesActivity: Boolean = showsUserInterface,
)
