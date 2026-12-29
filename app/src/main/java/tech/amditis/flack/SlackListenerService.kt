package tech.amditis.flack

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PatternMatcher
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import tech.amditis.flack.core.ApiReadOnlyReason
import tech.amditis.flack.core.ApiRoute
import tech.amditis.flack.core.ApiRouteResolver
import tech.amditis.flack.core.Capability
import tech.amditis.flack.core.Binding
import tech.amditis.flack.core.CapabilityCheck
import tech.amditis.flack.core.Observation
import tech.amditis.flack.core.ProbeContext
import tech.amditis.flack.core.Conversation
import tech.amditis.flack.core.ConversationIdShape
import tech.amditis.flack.core.FilterRow
import tech.amditis.flack.core.Message
import tech.amditis.flack.core.NotificationFeatures
import tech.amditis.flack.core.NotificationFilter
import tech.amditis.flack.core.RejectReason
import tech.amditis.flack.core.ReplyPlacement
import tech.amditis.flack.core.SLACK_PACKAGE
import tech.amditis.flack.core.DEFAULT_MAX_BINDINGS
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Watches Slack notifications and keeps the car copies in step with them.
 *
 * Other apps' notifications are dropped before anything is read. This app's own
 * notifications come from another package, so they can never loop back.
 */
class SlackListenerService : NotificationListenerService() {

    private var carSession: CarSession? = null
    internal var apiWorker: Executor = API_LOOKUP_WORKER
    internal var resolveApi: (ParsedNotification) -> ApiRoute = ::apiRoute
    internal var activeSources: () -> Array<out StatusBarNotification> = { activeNotifications.orEmpty() }
    private val main = Handler(Looper.getMainLooper())
    private data class Source(
        val group: String?, val summary: Boolean, val actions: List<PendingIntent>,
        val readable: Boolean, val identity: ParsedNotification.MessageIdentity?, val messaging: Boolean,
        val latestIncoming: Message?,
        /** The action a car reply to this notification uses. */
        val reply: PendingIntent?,
        /** Slack's plain Reply action in a one-to-one DM with a DM-shaped ID and no thread marker. */
        val dmReply: PendingIntent?,
        val threadMarker: Boolean,
    )
    private data class GroupMessage(val group: String, val identity: ParsedNotification.MessageIdentity)
    private val sources = HashMap<String, Source>()
    // Bounded session history also prevents a removed child being replayed as a summary.
    private val seenMessages = LinkedHashMap<GroupMessage, String>()
    // The newest message time the car was given for each Slack key. It holds no content, so it stays
    // when the shown messages are cleared and Slack's earlier lines are not read again (#95).
    private val readUpTo = LinkedHashMap<String, Long>()

    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            BridgeState.updateHealth.refresh(context)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(Intent.ACTION_PACKAGE_REPLACED).apply {
            addDataScheme("package")
            addDataSchemeSpecificPart(SLACK_PACKAGE, PatternMatcher.PATTERN_LITERAL)
            addDataSchemeSpecificPart(ANDROID_AUTO_PACKAGE, PatternMatcher.PATTERN_LITERAL)
        }
        // This protected system broadcast is observed only while the existing listener runs.
        ContextCompat.registerReceiver(this, packageChanges, filter, ContextCompat.RECEIVER_EXPORTED)
        BridgeState.updateHealth.refresh(this)
    }

    override fun onDestroy() {
        unregisterReceiver(packageChanges)
        super.onDestroy()
    }

    private fun describeSource(parsed: ParsedNotification): Source {
        val capability = CapabilityCheck.evaluate(parsed.facts, BridgeState.sourcePackages)
        val identity = parsed.newestMessageIdentity
        val mainDm = identity?.isGroup == false && !parsed.facts.hasThreadMarker &&
            NotificationFilter.conversationIdShape(identity.conversationId) == ConversationIdShape.DM
        return Source(
            parsed.groupKey,
            parsed.facts.isGroupSummary, parsed.actionIntents.filterNotNull(),
            capability !is Capability.Rejected,
            identity, parsed.hasMessagingMessages,
            parsed.facts.conversation?.messages?.lastOrNull { !it.fromSelf },
            reply = (capability as? Capability.Eligible)?.let { parsed.actionIntents[it.actionIndex] },
            dmReply = if (mainDm) CapabilityCheck.conversationReplyIndex(parsed.facts)?.let { parsed.actionIntents[it] } else null,
            threadMarker = parsed.facts.hasThreadMarker,
        )
    }

    private fun groupMessage(source: Source, parsed: ParsedNotification): GroupMessage? =
        source.group?.let { group -> parsed.newestMessageIdentity?.let { GroupMessage(group, it) } }

    /**
     * Whether two live notifications may hold the same reply [action]. Both cases need
     * positive evidence of one destination. Without it, a shared action stays a clash.
     */
    private fun mayShare(a: Source, b: Source, action: PendingIntent): Boolean = sameMessage(a, b) || sameDmReply(a, b, action)

    private fun mayShareWith(source: Source): (String, PendingIntent) -> Boolean =
        { otherKey, action -> sources[otherKey]?.let { mayShare(source, it, action) } == true }

    /**
     * A group summary and the child it represents (0.3.8 report, #73). The display match
     * in [coversSummary] lets missing IDs pass, so this also needs the same conversation
     * and type, and the same set of actions.
     */
    private fun sameMessage(a: Source, b: Source): Boolean = sameDestination(a, b) &&
        ((a.summary && coversSummary(b, a)) || (b.summary && coversSummary(a, b)))

    /**
     * Two messages in one DM, such as a new message and the summary of the one before it (#95).
     * Slack's Reply posts to the main conversation, so the same DM ID on both copies is one
     * destination. A thread marker on either copy, or a shared thread action, stays a clash.
     */
    private fun sameDmReply(a: Source, b: Source, action: PendingIntent): Boolean {
        val first = a.identity ?: return false
        val second = b.identity ?: return false
        return action == a.dmReply && action == b.dmReply &&
            first.conversationId == second.conversationId && compatibleMessageIds(first, second)
    }

    private fun sameDestination(a: Source, b: Source): Boolean {
        val first = a.identity ?: return false
        val second = b.identity ?: return false
        return sameConversation(first, second) &&
            first.isGroup != null && first.isGroup == second.isGroup &&
            a.actions.isNotEmpty() && a.actions.toSet() == b.actions.toSet()
    }

    /**
     * A titled conversation is named by its title. A one-to-one DM has no title
     * (0.3.11 report, #95). A sender's name or key does not name the destination or
     * the receiving account, so both copies must carry the same DM-shaped conversation ID.
     * A summary without a shortcut ID may carry it as an extras value (#95).
     */
    private fun sameConversation(a: ParsedNotification.MessageIdentity, b: ParsedNotification.MessageIdentity): Boolean = when {
        !a.title.isNullOrBlank() -> a.title == b.title
        a.isGroup == false -> b.title.isNullOrBlank() && a.conversationId == b.conversationId &&
            NotificationFilter.conversationIdShape(a.conversationId) == ConversationIdShape.DM
        else -> false
    }

    /**
     * Content-free evidence for #95: which kind of notification shares a message's reply
     * action when Flack refuses it, and how their conversation IDs and messages compare.
     */
    private fun recordRefusedSharing(key: String, source: Source) {
        fun label(item: Source): String {
            val kind = if (item.summary) "summary" else if (item.threadMarker) "thread" else "message"
            return "$kind=${NotificationFilter.conversationIdShape(item.identity?.conversationId).name}"
        }
        fun record(holder: Source, other: Source) {
            val reply = holder.reply ?: return
            if (holder.summary || reply !in other.actions || mayShare(holder, other, reply)) return
            val first = holder.identity
            val second = other.identity
            val ids = when {
                first?.conversationId == null || second?.conversationId == null -> "missing"
                first.conversationId == second.conversationId -> "same"
                else -> "different"
            }
            val message = if (first != null && first.message == second?.message) "same" else "different"
            BridgeState.countRefusedSharing("${label(holder)} with ${label(other)}; IDs $ids; $message message")
        }
        sources.forEach { (otherKey, other) ->
            if (otherKey != key) {
                record(source, other)
                record(other, source)
            }
        }
    }

    private fun sameNewestIncoming(previous: Source?, current: Source): Boolean {
        val incoming = previous?.latestIncoming ?: return false
        if (incoming != current.latestIncoming) return false
        val first = previous.identity ?: return false
        val second = current.identity ?: return false
        return compatibleMessageIds(first, second)
    }

    /** Missing identifiers may be filled in later; conflicting known IDs identify different messages. */
    private fun compatibleMessageIds(a: ParsedNotification.MessageIdentity, b: ParsedNotification.MessageIdentity): Boolean =
        (a.conversationId == null || b.conversationId == null || a.conversationId == b.conversationId) &&
            (a.senderKey == null || b.senderKey == null || a.senderKey == b.senderKey) &&
            (a.workspaceIds.isEmpty() || b.workspaceIds.isEmpty() || a.workspaceIds == b.workspaceIds)

    /** Group membership alone cannot establish that the child carries the summary's message. */
    private fun coversSummary(child: Source, summary: Source): Boolean {
        if (child.summary || !child.readable || child.group == null || child.group != summary.group) return false
        val childMessage = child.identity ?: return false
        val summaryMessage = summary.identity ?: return false
        // Slack summaries may have different headers or less metadata. Require the same
        // text and timestamp and preserve both copies when known IDs disagree.
        if (childMessage.message.text != summaryMessage.message.text ||
            childMessage.message.timestampMillis != summaryMessage.message.timestampMillis
        ) return false
        return compatibleMessageIds(childMessage, summaryMessage)
    }

    private fun rememberMessage(message: GroupMessage?, key: String) {
        if (message == null) return
        seenMessages.remove(message)
        seenMessages[message] = key
        if (seenMessages.size > DEFAULT_MAX_BINDINGS) seenMessages.remove(seenMessages.keys.first())
    }

    override fun onListenerConnected() {
        BridgeState.listenerConnected = true
        carSession = CarSession(this, ::onCarConnectionChanged).also { it.start() }
        // After a restart the registry is empty, so any car copy still showing holds a
        // dead token. Remove them rather than leave replies that can only be refused.
        if (BridgeState.registry.bindingCount() == 0) NotificationManagerCompat.from(this).cancelAll()
        // Messages already in the shade are a baseline, not new arrivals. Every Slack
        // notification's actions are recorded so no forwarded reply can share them.
        activeSources().filter(::isOwnProfileSource).forEach { sbn ->
            val parsed = SlackNotificationParser.parse(sbn)
            val source = describeSource(parsed)
            sources[sbn.key] = source
            rememberMessage(groupMessage(source, parsed), sbn.key)
            recordWithoutForwarding(sbn, parsed)
        }
    }

    private fun recordWithoutForwarding(sbn: StatusBarNotification, parsed: ParsedNotification) {
        val capability = CapabilityCheck.evaluate(parsed.facts, BridgeState.sourcePackages)
        val action = (capability as? Capability.Eligible)?.let { parsed.actionIntents[it.actionIndex] }
        if (capability !is Capability.Rejected) {
            BridgeState.registry.recordBaseline(sbn.key, parsed.fingerprint, action, parsed.actionIntents.filterNotNull())
        } else {
            refreshBindings(BridgeState.registry.recordOther(sbn.key, parsed.actionIntents.filterNotNull()))
        }
    }

    override fun onListenerDisconnected() {
        BridgeState.listenerConnected = false
        carSession?.stop()
        carSession = null
        // Without an observer the state is unknown; wait for the next one to report it.
        BridgeState.carConnected = false
        // The one call the docs allow here. Without it the system may leave Flack
        // unbound after an update or a kill until notification access is toggled.
        requestRebind(ComponentName(this, SlackListenerService::class.java))
        CarNotificationPublisher.cancel(this, BridgeState.registry.clear())
        sources.clear()
        seenMessages.clear()
        BridgeState.forgetShown()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!isOwnProfileSource(sbn)) return
        val parsed = SlackNotificationParser.parse(sbn)
        val source = describeSource(parsed)
        val previousSource = sources.put(sbn.key, source)
        val structureChanged = previousSource != null && (previousSource.group != source.group ||
            previousSource.summary != source.summary || previousSource.messaging != source.messaging)
        val sameNewestMessage = sameNewestIncoming(previousSource, source)
        recordRefusedSharing(sbn.key, source)
        val message = groupMessage(source, parsed)
        val previousKey = message?.let { seenMessages[it] }?.takeIf { it != sbn.key }
        val replacesKey = if (source.summary || source.group == null) null else sources.entries.firstOrNull { (key, summary) ->
            summary.summary && coversSummary(source, summary) &&
                BridgeState.registry.findBinding { it.notificationKey == key } != null
        }?.key
        val activeChild = source.summary && source.group != null && (
            sources.any { (key, other) -> key != sbn.key && coversSummary(other, source) } ||
                activeSources().any { other ->
                    isOwnProfileSource(other) && other.key != sbn.key && other.groupKey == source.group &&
                        other.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY == 0 &&
                        coversSummary(describeSource(SlackNotificationParser.parse(other)), source)
                }
            )
        val textActions = parsed.facts.replyActions.count { it.freeFormResultKeys.isNotEmpty() }
        val features = NotificationFeatures(
            parsed.hasMessagingMessages, textActions > 0,
            source.group != null, source.summary, activeChild,
            parsed.facts.conversationId,
            parsed.facts.conversation?.isGroup, parsed.facts.conversation?.messages?.isNotEmpty() == true,
            replacesSummary = replacesKey != null, alreadyForwarded = previousKey != null,
        )
        val decision = NotificationFilter.decide(features)
        BridgeState.recordFilter(decision, features, parsed.threadEvidence)
        if (sbn.packageName == SLACK_PACKAGE) {
            BridgeState.updateHealth.recordShape(features, decision, parsed.facts.replyActions, textActions, parsed.threadEvidence)
        }
        // Capture multi-action facts even when the selector can safely choose one,
        // so the driveway test still reveals Slack's actual action shape.
        if (textActions > 1) {
            BridgeState.replyActionDiagnostics.record(parsed.facts.replyActions)
        }
        if (!BridgeState.shouldForward(this)) {
            // Forward nothing, but keep the baseline and every action on record, so turning
            // the switch on or reaching the car neither replays old messages nor hides a
            // shared action.
            recordRouteFields(parsed, CapabilityCheck.evaluate(parsed.facts, BridgeState.sourcePackages))
            recordWithoutForwarding(sbn, parsed)
            rememberMessage(message, sbn.key)
            return
        }
        if (decision.row == FilterRow.ALREADY_FORWARDED) {
            refreshBindings(BridgeState.registry.recordOther(sbn.key, source.actions))
            BridgeState.registry.recordBaseline(sbn.key, parsed.fingerprint, null, source.actions)
            return
        }
        val checked = CapabilityCheck.evaluate(parsed.facts, BridgeState.sourcePackages)
        val capability = when {
            decision.row == FilterRow.SUMMARY_WITH_CHILD -> Capability.Rejected(RejectReason.SUMMARY_WITH_CHILD)
            decision.row == FilterRow.EMPTY && source.summary -> Capability.Rejected(RejectReason.EMPTY_SUMMARY)
            // Slack's own thread action posts under its message, so an unknown
            // conversation format does not turn it off (#73 ruling).
            decision.readOnly && checked !is Capability.Rejected &&
                (checked as? Capability.Eligible)?.rule?.placement != ReplyPlacement.THREAD ->
                Capability.ReadOnly(RejectReason.UNKNOWN_FORMAT)
            else -> checked
        }
        recordRouteFields(parsed, capability)
        when (capability) {
            is Capability.Rejected -> {
                BridgeState.countRejection(capability.reason)
                if (sbn.packageName == SLACK_PACKAGE && !source.summary && parsed.hasMessageSignal && previousSource != source) {
                    BridgeState.updateHealth.recordAttempt(this, posted = false)
                }
                refreshBindings(BridgeState.registry.recordOther(sbn.key, parsed.actionIntents.filterNotNull(),
                    mayShareWith(source)))
            }
            // Route order: Slack's original action, then the Slack API, then read-only.
            is Capability.ReadOnly -> {
                val noReplyAction = capability.reason == RejectReason.NO_REPLY_ACTION && parsed.facts.replyActions.none {
                    it.resultKeys.isNotEmpty() || it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY
                }
                val allowApiLookup = noReplyAction && parsed.facts.conversation?.isGroup == false &&
                    parsed.routeFields.shortcutId != null
                forward(sbn, parsed, null, capability, replacesKey, allowApiLookup, structureChanged, sameNewestMessage)
            }
            is Capability.Eligible -> forward(sbn, parsed, capability, replacesKey = replacesKey,
                structureChanged = structureChanged, sameNewestMessage = sameNewestMessage)
        }
    }

    /**
     * Leaving the car withdraws every copy and its token (SPEC.md section 7). What
     * was forwarded becomes the baseline, so reconnecting does not replay it.
     */
    fun onCarConnectionChanged(connected: Boolean) {
        BridgeState.carConnected = connected
        if (connected) BridgeState.updateHealth.refresh(this)
        if (!connected || !BridgeState.shouldForward(this)) BridgeState.withdrawCopies(this)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (!isOwnProfileSource(sbn)) return
        sources.remove(sbn.key)
        BridgeState.forgetShown(sbn.key)
        BridgeState.registry.remove(sbn.key)?.let { CarNotificationPublisher.cancel(this, listOf(it)) }
    }

    /** The Slack API destination for a message without a usable original action. */
    private fun apiRoute(parsed: ParsedNotification): ApiRoute {
        val conversation = parsed.facts.conversation ?: return ApiRoute.ReadOnly(ApiReadOnlyReason.NO_FIELD_MAPPING)
        val accounts = SlackSession.accounts(this)
        return ApiRouteResolver.resolve(conversation, parsed.routeFields, accounts::workspaces, SlackWorkspaceCheck(accounts, SlackHttp)::confirm)
    }

    private fun forward(
        sbn: StatusBarNotification,
        parsed: ParsedNotification,
        capability: Capability.Eligible?,
        readOnly: Capability.ReadOnly? = null,
        replacesKey: String? = null,
        allowApiLookup: Boolean = false,
        structureChanged: Boolean = false,
        sameNewestMessage: Boolean = false,
    ) {
        val action = capability?.let { parsed.actionIntents[it.actionIndex] }
        val original = parsed.facts.conversation ?: return
        val source = describeSource(parsed)
        val isThreadReply = capability?.let { CapabilityCheck.isThreadReply(parsed.facts.replyActions[it.actionIndex]) } == true
        val conversation = if (isThreadReply && original.title?.contains("thread", ignoreCase = true) != true) {
            original.copy(title = "${CapabilityCheck.contextLabel(original)} · thread")
        } else original
        val newestFromSelf = conversation.messages.last().fromSelf
        when (val result = BridgeState.registry.observe(sbn.key, parsed.fingerprint, action, capability?.resultKey, newestFromSelf,
            parsed.actionIntents.filterNotNull(), apiLookupPending = readOnly != null && allowApiLookup,
            replacesKey = replacesKey, forceGeneration = structureChanged, sameNewestMessage = sameNewestMessage,
            mayShare = mayShareWith(source))) {
            is Observation.Publish -> {
                refreshBindings(result.replyDisabled)
                val sharedAction = action != null && !result.binding.canReply
                val replyProblem = when {
                    sharedAction -> RejectReason.SHARED_REPLY_ACTION
                    allowApiLookup -> null
                    else -> readOnly?.reason
                }
                val posted = publish(result.binding, conversation, result.alert, capability?.rule?.placement ?: ReplyPlacement.UNSTATED)
                CarNotificationPublisher.cancel(this, result.evicted)
                val updateAttempt = if (sbn.packageName == SLACK_PACKAGE) {
                    val replyOffered = result.binding.canReply.takeUnless { allowApiLookup }
                    val id = result.binding.carNotificationId
                    when {
                        replacesKey != null -> BridgeState.updateHealth.recordReplacement(this, id, posted, replyOffered)
                        result.alert -> BridgeState.updateHealth.recordAttempt(this, posted, replyOffered,
                            summaryCopyId = id.takeIf { parsed.facts.isGroupSummary })
                        else -> null
                    }
                } else null
                if (posted) {
                    if (sharedAction) BridgeState.countAmbiguous()
                    if (capability != null && result.binding.canReply) BridgeState.countReplyRule(capability.rule)
                    if (!allowApiLookup) replyProblem?.let(BridgeState::countReadOnly)
                    rememberMessage(groupMessage(source, parsed), sbn.key)
                    // Withdraw a summary only after a readable child has taken its place.
                    if (!source.summary && source.group != null) {
                        sources.filter { (key, other) -> key != replacesKey && other.summary && coversSummary(source, other) }
                            .forEach { (key, other) ->
                                refreshBindings(BridgeState.registry.recordOther(key, other.actions, mayShareWith(other)))
                            }
                    }
                }
                if (posted && readOnly != null && allowApiLookup) {
                    resolveBeforePublishing(sbn, parsed, readOnly, result, updateAttempt)
                }
            }
            is Observation.Baseline -> {
                refreshBindings(result.replyDisabled)
                // A later child must also recognize the baseline's updated display metadata.
                rememberMessage(groupMessage(source, parsed), sbn.key)
            }
            is Observation.Unchanged -> Unit
        }
    }

    /** Keep the registry generation while the read-only lookup runs; removal/pause/update invalidates it. */
    private fun resolveBeforePublishing(
        sbn: StatusBarNotification,
        parsed: ParsedNotification,
        readOnly: Capability.ReadOnly,
        pending: Observation.Publish<PendingIntent>,
        updateAttempt: PlatformUpdateHealth.Attempt?,
    ) {
        fun complete(route: ApiRoute) {
            if (!BridgeState.registry.isCurrent(pending.binding) || !BridgeState.shouldForward(this)) return
            val conversation = parsed.facts.conversation ?: return
            when (route) {
                is ApiRoute.Certain -> {
                    val updated = BridgeState.registry.observe(sbn.key, parsed.fingerprint, null, null,
                        conversation.messages.last().fromSelf, parsed.actionIntents.filterNotNull(), route.destination)
                    if (updated is Observation.Publish) {
                        BridgeState.countApiRouted()
                        // Readout was already offered. Add the confirmed reply quietly.
                        val offered = publish(updated.binding, conversation, alert = false)
                        BridgeState.updateHealth.recordApiReply(this, updateAttempt, offered)
                    }
                }
                is ApiRoute.ReadOnly -> {
                    BridgeState.countReadOnly(readOnly.reason)
                    BridgeState.countApiReadOnly(route.reason)
                    publish(pending.binding, conversation, alert = false)
                    BridgeState.updateHealth.recordApiReply(this, updateAttempt, offered = false)
                }
            }
        }
        apiWorker.execute {
            if (BridgeState.registry.isCurrent(pending.binding)) {
                val route = resolveApi(parsed)
                main.post { complete(route) }
            }
        }
    }

    private fun publish(
        binding: Binding<PendingIntent>, conversation: Conversation, alert: Boolean,
        placement: ReplyPlacement = ReplyPlacement.UNSTATED,
    ): Boolean {
        val record = BridgeState.shownRecord(binding.notificationKey)
        if (record != ShownRecord.KEPT) {
            readUpTo[binding.notificationKey]?.let { time ->
                BridgeState.rememberShown(binding.notificationKey, EARLIER_ENTRY, conversation.messages.filter { it.timestampMillis in 1..time })
            }
        }
        val messages = BridgeState.unshownMessages(binding.notificationKey, binding.carNotificationId, conversation.messages)
        val posted = CarNotificationPublisher.post(this, binding,
            CarCopyContent(conversation.copy(messages = messages), placement), alert)
        if (posted) {
            val shown = minOf(messages.size, CarNotificationPublisher.MAX_MESSAGES)
            BridgeState.recordReadout(binding.token, CopyReadout(binding.carNotificationId, shown, messages.size - shown,
                conversation.messages.size - messages.size, record))
            BridgeState.rememberShown(binding.notificationKey, binding.carNotificationId, messages)
            rememberReadTime(binding.notificationKey, messages.maxOf { it.timestampMillis })
        }
        if (posted && alert) BridgeState.countForwarded()
        return posted
    }

    private fun rememberReadTime(key: String, time: Long) {
        readUpTo[key] = maxOf(time, readUpTo.remove(key) ?: 0L)
        if (readUpTo.size > DEFAULT_MAX_BINDINGS) readUpTo.remove(readUpTo.keys.first())
    }

    private fun refreshBindings(bindings: Collection<Binding<android.app.PendingIntent>>) {
        bindings.forEach { binding ->
            if (BridgeState.registry.isCurrent(binding)) {
                BridgeState.copyContent(binding.carNotificationId)?.let { copy ->
                    val reason = RejectReason.SHARED_REPLY_ACTION
                    if (CarNotificationPublisher.post(this, binding, copy, alert = false)) {
                        BridgeState.countReadOnly(reason)
                    }
                }
                BridgeState.countAmbiguous()
            } else {
                CarNotificationPublisher.cancel(this, listOf(binding))
            }
        }
    }

    /** Shapes only, for the sign-in route's field mapping (docs/SLACK_SIGN_IN.md). */
    private fun recordRouteFields(parsed: ParsedNotification, capability: Capability) {
        val route = when (capability) {
            is Capability.Eligible -> "ELIGIBLE(${capability.rule.name})"
            is Capability.ReadOnly -> "READ_ONLY(${capability.reason.name})"
            is Capability.Rejected -> return
        }
        val conversation = parsed.facts.conversation
        val newest = conversation?.messages?.lastOrNull { !it.fromSelf }
        BridgeState.routeFieldProbe.record(
            route,
            conversation?.isGroup,
            parsed.routeFields,
            ProbeContext(conversation?.title, newest?.senderName, newest?.timestampMillis),
        )
    }

    private fun isOwnProfileSource(sbn: StatusBarNotification) =
        sbn.packageName in BridgeState.sourcePackages && sbn.user == Process.myUserHandle()

    private companion object {
        /** Stands for a car entry that is gone. Real car notification IDs start at 1. */
        const val EARLIER_ENTRY = 0
        val API_LOOKUP_WORKER: Executor = Executors.newSingleThreadExecutor()
    }
}
