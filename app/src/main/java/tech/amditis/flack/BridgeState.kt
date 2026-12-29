package tech.amditis.flack

import android.app.PendingIntent
import android.content.Context
import androidx.core.content.edit
import tech.amditis.flack.core.ApiReadOnlyReason
import tech.amditis.flack.core.ConsumeRejection
import tech.amditis.flack.core.DEFAULT_MAX_BINDINGS
import tech.amditis.flack.core.Message
import tech.amditis.flack.core.RejectReason
import tech.amditis.flack.core.ReplyActionDiagnostics
import tech.amditis.flack.core.ReplyRule
import tech.amditis.flack.core.RouteFieldProbe
import tech.amditis.flack.core.SLACK_PACKAGE
import tech.amditis.flack.core.SessionRegistry
import tech.amditis.flack.core.FilterDecision
import tech.amditis.flack.core.FilterRow
import tech.amditis.flack.core.NotificationFeatures
import java.security.SecureRandom
import java.util.EnumMap

/** Result of the last reply, in the words of SPEC.md section 8. Never "delivered". */
enum class HandoffStatus(val label: String) {
    NONE("No reply yet"),
    HANDED_TO_SLACK("Handed to Slack (delivery not confirmed)"),
    HANDOFF_FAILED("Handoff failed: Slack's reply action was cancelled"),
    REJECTED("Reply refused by the bridge"),
    POSTED("Posted to Slack (Slack confirmed)"),
    POSTED_PLACE_UNCONFIRMED("Posted to Slack, but Slack's answer did not confirm the same conversation and thread"),
    NOT_SENT("Not sent"),
    NOT_SENT_SIGN_IN("Not sent: sign in to this Slack workspace again"),
    OUTCOME_UNKNOWN("Outcome unknown: check Slack before sending it again"),
}

internal enum class AndroidAutoSetup(val label: String) {
    UNAVAILABLE("Android Auto unavailable"),
    UNCONFIRMED("not checked for this version"),
    CONFIRMED("checked by the user"),
    VERSION_CHANGED("Android Auto version changed; recheck"),
}

/**
 * Process-wide state. Everything here is in memory and content-free, except the
 * registry's action handles. Setup choices are saved without message data.
 */
object BridgeState {
    private const val PREFS = "bridge"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_AUTO_CONFIRMED_VERSION = "android_auto_confirmed_version"
    private const val KEY_CAR_ONLY = "car_only"
    private const val KEY_HIDE_COPIES = "hide_phone_copies"

    private val random = SecureRandom()

    /** Apps whose notifications Flack reads: Slack, plus the fake Slack in debug builds. */
    val sourcePackages: Set<String> = buildSet {
        add(SLACK_PACKAGE)
        if (BuildConfig.FIXTURE_PACKAGE.isNotEmpty()) add(BuildConfig.FIXTURE_PACKAGE)
    }

    val registry = SessionRegistry<PendingIntent>({
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        bytes.joinToString("") { "%02x".format(it) }
    })

    // The conversation each car copy shows, so it can be reposted after a reply. Memory only.
    private val copies = HashMap<Int, CarCopyContent>()
    // Per Slack key: each message given to the car and the car entry that first showed it.
    // Slack keeps earlier lines in its notification; a new car entry must not read them again (#95).
    // Memory only; cleared with the source, on withdrawal and when the listener disconnects.
    private val shownInCar = LinkedHashMap<String, LinkedHashMap<Message, Int>>()
    // Slack keys whose record was cleared, with the newest message time it held and how many messages
    // had that time. Neither is content, so they stay, and the next car entry does not read Slack's
    // earlier lines again (#95).
    private val clearedShown = LinkedHashMap<String, Pair<Long, Int>>()
    // First readout of each car entry: a quiet update can replace the token but not the entry's counts.
    private val entryReadouts = LinkedHashMap<Int, CopyReadout>()

    private val rejections = EnumMap<RejectReason, Int>(RejectReason::class.java)
    private val readOnlyReasons = EnumMap<RejectReason, Int>(RejectReason::class.java)
    // Fixed words and ID shapes only (at most 25 lines): what shared a refused reply action (#95).
    private val refusedSharing = java.util.TreeMap<String, Int>()
    private val replyRules = EnumMap<ReplyRule, Int>(ReplyRule::class.java)
    private val replyRejections = EnumMap<ConsumeRejection, Int>(ConsumeRejection::class.java)
    private val apiReadOnlyReasons = EnumMap<ApiReadOnlyReason, Int>(ApiReadOnlyReason::class.java)
    private val filterCounts = EnumMap<FilterRow, Int>(FilterRow::class.java)
    private val filterCases = ArrayDeque<String>()
    val replyActionDiagnostics = ReplyActionDiagnostics()
    val routeFieldProbe = RouteFieldProbe()
    private data class CopyRecord(val id: Int, val channel: String, var opened: Boolean = false, var readout: CopyReadout? = null)
    private val copyRecords = LinkedHashMap<String, CopyRecord>()
    private var nextCopyRecord = 1
    private val postOutcomes = ArrayDeque<CopyPostAttempt>()
    @Volatile internal var onStatusChange: (() -> Unit)? = null
    internal val updateHealth = PlatformUpdateHealth { onStatusChange?.invoke() }
    val lastPostOutcome: CopyPostOutcome?
        @Synchronized get() = postOutcomes.lastOrNull()?.outcome

    @Volatile var listenerConnected = false

    /** True while Android Auto is projecting from this phone. Set by [CarSession]. */
    @Volatile var carConnected = false
    @Volatile var lastHandoff = HandoffStatus.NONE
        private set
    /** Slack's error word for the last reply, if it had one. */
    @Volatile var lastSlackCode: String? = null
        private set
    @Volatile var apiRouted = 0
        private set
    @Volatile var forwarded = 0
        private set
    @Volatile var ambiguous = 0
        private set
    @Volatile var acknowledged = 0
        private set

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_ENABLED, enabled) }
        if (!enabled) {
            withdrawCopies(context)
            CarNotificationPublisher.dismissReplyStatus(context)
        }
    }

    /** On by default: copies exist only during an Android Auto session (SPEC.md section 5). */
    fun isCarOnly(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CAR_ONLY, true)

    fun setCarOnly(context: Context, carOnly: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_CAR_ONLY, carOnly) }
        if (!shouldForward(context)) withdrawCopies(context)
    }

    /** Phone quieting can also suppress car alerts; prefer the field-tested alerting mode. */
    fun hidesPhoneCopies(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HIDE_COPIES, false)

    fun setHidePhoneCopies(context: Context, hide: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_HIDE_COPIES, hide) }
        // Switching channels withdraws old copies and tokens. Receive a new Slack
        // message to test the new mode; never restore a spent reply capability.
        withdrawCopies(context)
    }

    /** A repost with a new token, as when replies are turned off, keeps its car entry's first readout. */
    @Synchronized fun recordCopy(token: String, channel: String, carId: Int) {
        if (token in copyRecords) return
        if (copyRecords.size == 20) copyRecords.remove(copyRecords.keys.first())
        copyRecords[token] = CopyRecord(nextCopyRecord++, channel, readout = entryReadouts[carId])
    }

    @Synchronized fun acknowledgeCopy(token: String) {
        copyRecords[token]?.opened = true
        countAcknowledged()
    }

    @Synchronized fun copyDiagnostics(): String = buildString {
        appendLine("Copy post attempts (last 20):")
        postOutcomes.forEach {
            appendLine("  outcome=${it.outcome}; channel=${it.channel}; areNotificationsEnabled=${it.notificationsEnabled}; " +
                "importance=${it.importance}; channelBlocked=${it.importance?.let { value -> value == 0 }}; " +
                "groupBlocked=${it.groupBlocked}; exceptionClass=${it.exceptionClass}")
        }
        appendLine("Recent copies (last 20):")
        copyRecords.values.forEach {
            // Kept short: the probe and action sections share the report limit.
            val readout = it.readout?.let { r -> "entry ${r.carId}: shown ${r.shown}, over limit ${r.overLimit}, left out ${r.leftOut}, record ${r.record}" }
                ?: "entry not recorded"
            appendLine("  Copy ${it.id}: channel=${it.channel}; opened in Android Auto=${it.opened}; $readout")
        }
        appendLine("Android Auto display: Not reported by the host. Opened confirms its mark-as-read action only.")
    }

    /** Our channel's state and the exception class, never source data or exception text. Memory only. */
    fun recordPost(attempt: CopyPostAttempt) {
        synchronized(this) {
            if (postOutcomes.size == 20) postOutcomes.removeFirst()
            postOutcomes.addLast(attempt)
        }
        onStatusChange?.invoke()
    }

    /** Forward new messages only when switched on and, unless the user opted out, in the car. */
    fun shouldForward(context: Context): Boolean =
        isEnabled(context) && (carConnected || !isCarOnly(context))

    /** Remember which Android Auto version the user checked. The host switch is private. */
    internal fun androidAutoSetup(context: Context, version: Long?): AndroidAutoSetup {
        if (version == null) return AndroidAutoSetup.UNAVAILABLE
        val confirmed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_AUTO_CONFIRMED_VERSION, -1)
        return when (confirmed) {
            -1L -> AndroidAutoSetup.UNCONFIRMED
            version -> AndroidAutoSetup.CONFIRMED
            else -> AndroidAutoSetup.VERSION_CHANGED
        }
    }

    internal fun confirmAndroidAuto(context: Context, version: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putLong(KEY_AUTO_CONFIRMED_VERSION, version) }
    }

    @Synchronized fun countRejection(reason: RejectReason) {
        rejections[reason] = (rejections[reason] ?: 0) + 1
    }

    @Synchronized fun recordFilter(decision: FilterDecision, features: NotificationFeatures, threadEvidence: String = "none") {
        filterCounts[decision.row] = (filterCounts[decision.row] ?: 0) + 1
        if (filterCases.size == 20) filterCases.removeFirst()
        filterCases.addLast("row=${decision.row}; action=${decision.action}; ${features.report()}; threadKeys=$threadEvidence")
    }

    /** Detailed structure belongs in the exported test report, not the status screen. */
    @Synchronized fun filterDiagnostics(): String = buildString {
        if (filterCounts.isEmpty()) return@buildString
        appendLine("Slack notification filter rules:")
        filterCounts.forEach { (row, count) -> appendLine("  ${row.name}: $count") }
        appendLine("Observed notification features (last 20):")
        filterCases.forEachIndexed { index, case -> appendLine("  Case ${index + 1}: $case") }
    }

    @Synchronized fun countReadOnly(reason: RejectReason) {
        readOnlyReasons[reason] = (readOnlyReasons[reason] ?: 0) + 1
    }

    @Synchronized fun countReplyRule(rule: ReplyRule) {
        replyRules[rule] = (replyRules[rule] ?: 0) + 1
    }

    @Synchronized fun countReplyRejection(reason: ConsumeRejection) {
        replyRejections[reason] = (replyRejections[reason] ?: 0) + 1
        recordHandoff(HandoffStatus.REJECTED)
    }

    @Synchronized fun countApiRouted() { apiRouted++ }

    @Synchronized fun countApiReadOnly(reason: ApiReadOnlyReason) {
        apiReadOnlyReasons[reason] = (apiReadOnlyReasons[reason] ?: 0) + 1
    }

    @Synchronized fun rememberCopyContent(carId: Int, content: CarCopyContent) { copies[carId] = content }
    @Synchronized fun forgetCopyContent(carId: Int) { copies.remove(carId) }
    @Synchronized fun copyContent(carId: Int): CarCopyContent? = copies[carId]

    /** Withdraws every car copy and its token, and forgets what the car was shown. */
    fun withdrawCopies(context: Context) {
        CarNotificationPublisher.cancel(context, registry.withdrawAll())
        forgetShown()
    }

    /** What [key]'s record held before a car post: messages kept, a cleared record, or none yet. */
    @Synchronized fun shownRecord(key: String): ShownRecord = when (key) {
        in shownInCar -> ShownRecord.KEPT
        in clearedShown -> ShownRecord.CLEARED
        else -> ShownRecord.NONE
    }

    /** Counts for the report's copy line, from the first post of its car entry. No text or IDs. */
    @Synchronized fun recordReadout(token: String, readout: CopyReadout) {
        val first = entryReadouts.getOrPut(readout.carId) { readout }
        if (entryReadouts.size > 20) entryReadouts.remove(entryReadouts.keys.first())
        copyRecords[token]?.let { if (it.readout == null) it.readout = first }
    }

    /** [messages] less those an earlier car entry showed for [key]; never empty while [messages] has one. */
    @Synchronized fun unshownMessages(key: String, carId: Int, messages: List<Message>): List<Message> {
        val shown = shownInCar[key] ?: clearedShown[key]?.let { (time, count) ->
            // Car entry 0 stands for one that is gone. Real entries start at 1.
            LinkedHashMap<Message, Int>().also { earlier ->
                messages.filter { it.timestampMillis in 1 until time }.forEach { earlier[it] = 0 }
                if (time > 0) messages.filter { it.timestampMillis == time }.take(count).forEach { earlier[it] = 0 }
                shownInCar[key] = earlier
            }
        }
        // A quiet update of the same entry keeps what that entry already showed.
        return messages.filter { shown?.get(it).let { first -> first == null || first == carId } }
            .ifEmpty { messages.takeLast(1) }
    }

    @Synchronized fun rememberShown(key: String, carId: Int, messages: List<Message>) {
        val shown = shownInCar.remove(key) ?: LinkedHashMap()
        shownInCar[key] = shown
        messages.forEach { shown.putIfAbsent(it, carId) }
        while (shown.size > DEFAULT_MAX_BINDINGS) shown.remove(shown.keys.first())
        if (shownInCar.size > DEFAULT_MAX_BINDINGS) markCleared(shownInCar.keys.first())
    }

    /** Forgets [key]'s record, or every record when [key] is null. */
    @Synchronized fun forgetShown(key: String? = null) {
        val forgotten = if (key == null) shownInCar.keys.toList() else listOfNotNull(key.takeIf { it in shownInCar })
        forgotten.forEach(::markCleared)
    }

    private fun markCleared(key: String) {
        val times = shownInCar.remove(key).orEmpty().keys.map { it.timestampMillis }
        val newest = times.maxOrNull() ?: 0L
        val mark = newest to times.count { it == newest }
        clearedShown[key] = maxOf(mark, clearedShown.remove(key) ?: mark, compareBy<Pair<Long, Int>>({ it.first }, { it.second }))
        if (clearedShown.size > DEFAULT_MAX_BINDINGS) clearedShown.remove(clearedShown.keys.first())
    }

    @Synchronized fun countForwarded() { forwarded++ }
    @Synchronized fun countAmbiguous() { ambiguous++ }

    @Synchronized fun countRefusedSharing(shape: String) {
        if (shape in refusedSharing || refusedSharing.size < 25) refusedSharing[shape] = (refusedSharing[shape] ?: 0) + 1
    }
    @Synchronized fun countAcknowledged() { acknowledged++ }
    @Synchronized fun recordHandoff(status: HandoffStatus, slackCode: String? = null) {
        lastHandoff = status
        lastSlackCode = slackCode
    }

    /** Text for the status screen. Counts and labels only, never message content. */
    @Synchronized fun diagnostics(): String = buildString {
        appendLine("Forwarded to the car: $forwarded")
        appendLine("Replies disabled as ambiguous: $ambiguous")
        appendLine("Opened in the car: $acknowledged")
        appendLine("Last reply: ${lastHandoff.label}${lastSlackCode?.let { " (Slack: $it)" }.orEmpty()}")
        appendLine("Reply offered through the Slack API: $apiRouted")
        if (readOnlyReasons.isNotEmpty()) {
            appendLine()
            appendLine("Slack notifications read-only (reply not offered):")
            readOnlyReasons.forEach { (reason, count) -> appendLine("  ${reason.name}: $count") }
        }
        if (refusedSharing.isNotEmpty()) {
            appendLine()
            appendLine("Reply actions refused because another notification has the same one, by conversation ID shape:")
            refusedSharing.forEach { (shapes, count) -> appendLine("  $shapes: $count") }
        }
        if (replyRules.isNotEmpty()) {
            appendLine()
            appendLine("Slack reply actions offered, by the rule that chose them:")
            replyRules.forEach { (rule, count) -> appendLine("  ${rule.name}: $count") }
        }
        if (apiReadOnlyReasons.isNotEmpty()) {
            appendLine()
            appendLine("Slack API reply not offered:")
            apiReadOnlyReasons.forEach { (reason, count) -> appendLine("  ${reason.name}: $count") }
        }
        if (rejections.isNotEmpty()) {
            appendLine()
            appendLine("Slack notifications not forwarded:")
            rejections.forEach { (reason, count) -> appendLine("  ${reason.name}: $count") }
        }
        if (replyRejections.isNotEmpty()) {
            appendLine()
            appendLine("Replies refused:")
            replyRejections.forEach { (reason, count) -> appendLine("  ${reason.name}: $count") }
        }
    }
}

/** What the shown-message record held for a Slack key before a car post (#95). */
enum class ShownRecord { NONE, KEPT, CLEARED }

/**
 * Message counts of car entry [carId] (Flack's local notification number): shown, cut by the
 * car's message limit, and left out because an earlier entry showed them.
 */
data class CopyReadout(val carId: Int, val shown: Int, val overLimit: Int, val leftOut: Int, val record: ShownRecord)
