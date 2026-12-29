package tech.amditis.flack.core

/** Replies longer than this are refused, never shortened (SPEC.md section 8). */
const val MAX_REPLY_LENGTH = 4000

/** Provisional product limit from SPEC.md section 7, not an Android limit. */
const val DEFAULT_MAX_BINDINGS = 50

/** One forwarded conversation and its current single-use reply token. */
data class Binding<A : Any>(
    val notificationKey: String,
    val generation: Long,
    val token: String,
    /** Stable for a message; a new arrival gets a new Android notification. */
    val carNotificationId: Int,
    /** Slack's original reply action. Null when the copy uses the API route or is read-only. */
    val action: A?,
    val resultKey: String?,
    /** The certain API destination, used only when there is no original action. */
    val apiRoute: ApiDestination? = null,
) {
    /** False for a read-only copy, whose token can never dispatch. */
    val canReply: Boolean get() = (action != null && resultKey != null) || apiRoute != null
}

sealed interface Observation<A : Any> {
    /** A new generation to publish. [alert] identifies a distinct incoming message. */
    data class Publish<A : Any>(
        val binding: Binding<A>,
        val alert: Boolean,
        val evicted: List<Binding<A>>,
        val replyDisabled: List<Binding<A>> = emptyList(),
    ) : Observation<A>

    /** The same content seen again. Nothing changes and no new token is made. */
    class Unchanged<A : Any> : Observation<A>

    /** Already seen before forwarding began. Updated actions can still disable another reply. */
    class Baseline<A : Any>(val replyDisabled: List<Binding<A>> = emptyList()) : Observation<A>

}

enum class ConsumeRejection { UNKNOWN_OR_EXPIRED, ALREADY_CONSUMED, NO_REPLY_ACTION, EMPTY, TOO_LONG }

sealed interface ConsumeResult<A : Any> {
    data class Dispatch<A : Any>(val binding: Binding<A>, val text: String) : ConsumeResult<A>
    /** [binding] is the current binding when the token was known, so its copy can be refreshed. */
    data class Rejected<A : Any>(val reason: ConsumeRejection, val binding: Binding<A>? = null) : ConsumeResult<A>
}

/**
 * In-memory reply bindings, keyed by source notification.
 *
 * Rules (SPEC.md sections 6 to 8):
 * - Every content change makes a new generation and a new token. Old tokens die.
 * - A token dispatches at most once. Invalid text does not use it up.
 * - A reply whose action appears on another live notification is disabled; readout stays.
 *   The exception is an action the caller shows to have one destination (mayShare).
 * - Nothing here is written to disk.
 *
 * [A] is the platform's action handle. On Android it is the PendingIntent, whose
 * equals() compares the target operation.
 */
class SessionRegistry<A : Any>(
    private val newToken: () -> String,
    private val maxBindings: Int = DEFAULT_MAX_BINDINGS,
) {
    private class Entry<A : Any>(val binding: Binding<A>, val fingerprint: String, var consumed: Boolean)

    // Insertion order is update order, so the first entry is the oldest.
    private val entries = LinkedHashMap<String, Entry<A>>()
    private val baseline = HashMap<String, String>()
    private val conflicted = HashMap<String, MutableSet<A>>()

    /**
     * The actions last seen on every live Slack notification, forwarded or not.
     * A shared action stays disabled for the life of its source notification.
     * A different action must pass the same checks before it can be used.
     */
    private val knownActions = HashMap<String, Set<A>>()
    private var nextGeneration = 1L
    private var nextCarId = 1

    /** An eligible notification already present when the listener connected. */
    @Synchronized
    fun recordBaseline(notificationKey: String, fingerprint: String, action: A?, actions: Collection<A> = listOfNotNull(action)) {
        if (notificationKey in entries) return
        baseline[notificationKey] = fingerprint
        knownActions[notificationKey] = actions.toSet()
    }

    /**
     * A Slack notification that cannot be forwarded. Its actions are remembered so
     * no forwarded conversation can share them. Returns this key's removed binding
     * and current read-only bindings whose reply actions were disabled.
     *
     * [mayShare] says whether the live notification with that key may hold that same
     * action, because both send a reply to one destination. Any other sharing is a clash.
     */
    @Synchronized
    fun recordOther(notificationKey: String, actions: Collection<A>, mayShare: (String, A) -> Boolean = { _, _ -> false }): List<Binding<A>> {
        baseline.remove(notificationKey)
        knownActions[notificationKey] = actions.toSet()
        val withdrawn = mutableListOf<Binding<A>>()
        entries.remove(notificationKey)?.let { withdrawn.add(it.binding) }
        withdrawn.addAll(disableReplies(replyOwners(notificationKey, actions, mayShare)))
        return withdrawn
    }

    @Synchronized
    fun observe(
        notificationKey: String,
        fingerprint: String,
        action: A?,
        resultKey: String?,
        newestFromSelf: Boolean,
        actions: Collection<A> = listOfNotNull(action),
        apiRoute: ApiDestination? = null,
        // A duplicate source callback must not reset a confirmed route or its consumed token.
        apiLookupPending: Boolean = false,
        // A child takes over the same message's summary copy without a second alert or reply attempt.
        replacesKey: String? = null,
        // A format change expires pending API lookups; unchanged content stays quiet and consumed.
        forceGeneration: Boolean = false,
        // Changes to action metadata or older history aren't new incoming messages.
        sameNewestMessage: Boolean = false,
        // Whether another notification may hold the same action; see recordOther.
        mayShare: (String, A) -> Boolean = { _, _ -> false },
    ): Observation<A> {
        // The original action comes first; the API route is only for messages without one.
        require(action == null || apiRoute == null) { "one reply route per binding" }
        val previousTarget = entries[notificationKey]
        val replaced = replacesKey?.let { entries.remove(it) }
        val previousActions = knownActions[notificationKey]
        knownActions[notificationKey] = actions.toSet()
        val disabled = disableReplies(replyOwners(notificationKey, actions, mayShare))
        if (action != null && clashes(notificationKey, action, mayShare)) conflicted.getOrPut(notificationKey) { mutableSetOf() }.add(action)
        val safeAction = action.takeUnless { it in conflicted[notificationKey].orEmpty() }
        val safeKey = resultKey.takeIf { safeAction != null }
        val existing = replaced ?: previousTarget
        // Same content and the same reply capability: a repeated callback.
        if (!forceGeneration && replaced == null && existing != null &&
            disabled.isEmpty() &&
            existing.fingerprint == fingerprint &&
            existing.binding.action == safeAction &&
            existing.binding.resultKey == safeKey &&
            (existing.binding.apiRoute == apiRoute || apiLookupPending) &&
            previousActions == actions.toSet()
        ) {
            return Observation.Unchanged()
        }
        if (existing == null) {
            val baselineFingerprint = baseline.remove(notificationKey)
            // The listener retains the newest incoming message across pause/reconnect.
            // Changes to its title, history or reply actions do not make it a new arrival.
            if (baselineFingerprint != null && (sameNewestMessage ||
                    (baselineFingerprint == fingerprint && previousActions == actions.toSet()))) {
                baseline[notificationKey] = fingerprint
                return Observation.Baseline(disabled)
            }
        }

        val alert = replaced == null && !newestFromSelf && existing?.fingerprint != fingerprint &&
            (existing == null || !sameNewestMessage)
        val binding = Binding(
            notificationKey = notificationKey,
            generation = nextGeneration++,
            token = newToken(),
            carNotificationId = if (alert) nextCarId++ else existing?.binding?.carNotificationId ?: nextCarId++,
            action = safeAction,
            resultKey = safeKey,
            apiRoute = apiRoute,
        )
        entries.remove(notificationKey)
        entries[notificationKey] = Entry(binding, fingerprint,
            consumed = replaced?.consumed ?: existing?.takeIf { it.fingerprint == fingerprint }?.consumed ?: false)

        val evicted = mutableListOf<Binding<A>>()
        if (previousTarget != null && previousTarget.binding.carNotificationId != binding.carNotificationId) {
            evicted.add(previousTarget.binding)
        }
        while (entries.size > maxBindings) {
            val oldestKey = entries.keys.first()
            evicted.add(entries.remove(oldestKey)!!.binding)
        }
        return Observation.Publish(binding, alert, evicted, disabled)
    }

    private fun disableReplies(keys: List<String>): List<Binding<A>> = keys.mapNotNull { key ->
        val entry = entries[key] ?: return@mapNotNull null
        val action = entry.binding.action ?: return@mapNotNull null
        conflicted.getOrPut(key) { mutableSetOf() }.add(action)
        val readOnly = entry.binding.copy(generation = nextGeneration++, token = newToken(), action = null, resultKey = null)
        entries[key] = Entry(readOnly, entry.fingerprint, consumed = false)
        readOnly
    }

    /** The source notification is gone. Returns the binding whose car notification must be removed. */
    @Synchronized
    fun remove(notificationKey: String): Binding<A>? {
        baseline.remove(notificationKey)
        conflicted.remove(notificationKey)
        knownActions.remove(notificationKey)
        return entries.remove(notificationKey)?.binding
    }

    /**
     * The switch was turned off. Every binding is withdrawn, but the record of
     * live Slack notifications and their actions stays, so turning it back on
     * cannot miss a shared action.
     */
    @Synchronized
    fun withdrawAll(): List<Binding<A>> {
        val all = entries.values.map { it.binding }
        // What was already forwarded becomes the baseline, so it is not replayed
        // as new when the switch comes back on.
        entries.forEach { (key, entry) -> baseline[key] = entry.fingerprint }
        entries.clear()
        return all
    }

    /** The listener disconnected. Returns every binding so its car notification can be removed. */
    @Synchronized
    fun clear(): List<Binding<A>> {
        val all = entries.values.map { it.binding }
        entries.clear()
        baseline.clear()
        conflicted.clear()
        knownActions.clear()
        return all
    }

    private fun clashes(notificationKey: String, action: A, mayShare: (String, A) -> Boolean): Boolean =
        knownActions.any { (key, known) ->
            // An action another conversation has already held stays unsafe for a new copy.
            key != notificationKey && action in known && (!mayShare(key, action) || action in conflicted[key].orEmpty())
        }

    private fun replyOwners(notificationKey: String, actions: Collection<A>, mayShare: (String, A) -> Boolean): List<String> =
        entries.filter { (key, entry) ->
            val held = entry.binding.action
            key != notificationKey && held != null && held in actions && !mayShare(key, held)
        }.keys.toList()

    @Synchronized
    fun consume(token: String, text: String?): ConsumeResult<A> {
        val entry = entries.values.firstOrNull { it.binding.token == token }
            ?: return ConsumeResult.Rejected(ConsumeRejection.UNKNOWN_OR_EXPIRED)
        if (!entry.binding.canReply) {
            return ConsumeResult.Rejected(ConsumeRejection.NO_REPLY_ACTION, entry.binding)
        }
        if (entry.consumed) return ConsumeResult.Rejected(ConsumeRejection.ALREADY_CONSUMED, entry.binding)
        if (text.isNullOrBlank()) return ConsumeResult.Rejected(ConsumeRejection.EMPTY, entry.binding)
        if (text.length > MAX_REPLY_LENGTH) return ConsumeResult.Rejected(ConsumeRejection.TOO_LONG, entry.binding)
        entry.consumed = true
        return ConsumeResult.Dispatch(entry.binding, text)
    }

    @Synchronized
    fun bindingCount(): Int = entries.size

    /** The current binding that [matches] picks, or null. Used by debug test hooks to target one source exactly. */
    @Synchronized
    fun findBinding(matches: (Binding<A>) -> Boolean): Binding<A>? = entries.values.map { it.binding }.firstOrNull(matches)

    /** True while [binding] is still the newest generation for its notification. */
    @Synchronized
    fun isCurrent(binding: Binding<A>): Boolean = entries[binding.notificationKey]?.binding == binding
}
