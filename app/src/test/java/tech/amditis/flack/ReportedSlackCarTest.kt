package tech.amditis.flack

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.View
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executor

/** Synthetic equivalents of the content-free car reports; no device dump. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReportedSlackCarTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val manager get() = shadowOf(nm)
    private lateinit var listener: SlackListenerService

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("bridge", Application.MODE_PRIVATE).edit().clear().commit()
        BridgeState.registry.clear()
        BridgeState.setEnabled(app, true)
        listener = Robolectric.buildService(SlackListenerService::class.java).create().get()
        listener.onCarConnectionChanged(true)
        listener.apiWorker = Executor { it.run() }
        listener.resolveApi = { error("An ambiguous notification must not use the Slack API fallback") }
    }

    @After fun tearDown() {
        BridgeState.setEnabled(app, false)
        BridgeState.carConnected = false
        BridgeState.registry.clear()
    }

    private fun reportedMessage(
        key: String, shortcut: String = "C12345678", withMarkRead: Boolean = true, text: String = "Lunch at noon?",
        history: List<Pair<String?, String>> = emptyList(),
        timestampStartMillis: Long = 1_000L,
        group: Boolean? = !shortcut.startsWith("D"),
    ): StatusBarNotification {
        val source = SyntheticSlack.dm(app, key = key, title = if (group == true) "Paper room" else null,
            text = text, isGroup = group, shortcutId = shortcut, extraMessages = history,
            extraReply = SyntheticSlack.replyIntent(app, "$key-thread"),
            replySemanticAction = 0, extraReplySemanticAction = 0, replyShowsUserInterface = true,
            timestampStartMillis = timestampStartMillis)
        val actions = source.notification.actions
        val read = Notification.Action.Builder(null, "Mark as read", SyntheticSlack.replyIntent(app, "$key-read"))
            .setSemanticAction(2).build()
        val notification = Notification.Builder.recoverBuilder(app, source.notification).setGroup("synthetic-slack").build()
        notification.actions = if (withMarkRead) arrayOf(read, actions[1], actions[0]) else arrayOf(actions[1], actions[0])
        return SyntheticSlack.statusBar(notification, key)
    }

    private fun carReply(copy: Notification): NotificationCompat.Action {
        val visible = (0 until NotificationCompat.getActionCount(copy)).mapNotNull { NotificationCompat.getAction(copy, it) }
        val actions = visible + NotificationCompat.getInvisibleActions(copy)
        val read = actions.single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }
        assertFalse(read.showsUserInterface)
        val reply = actions.single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY }
        assertFalse(reply.showsUserInterface)
        val replyIntent = requireNotNull(reply.actionIntent) { "Posted car reply must have a PendingIntent" }
        assertFalse(replyIntent.isImmutable)
        assertTrue(reply.remoteInputs!!.single().allowFreeFormInput)
        return reply
    }

    private fun dictate(action: NotificationCompat.Action, text: String) {
        val inputs = action.remoteInputs!!
        val reply = Intent(shadowOf(action.actionIntent).savedIntent)
        RemoteInput.addResultsToIntent(inputs, reply, Bundle().apply { putCharSequence(inputs.single().resultKey, text) })
        CarActionReceiver().onReceive(app, reply)
    }

    private fun slackReplies() = shadowOf(app).broadcastIntents.filter { it.action == "test.slack.REPLY" }

    /** The coordinator ruling (#73): Reply in a one-to-one DM, Reply in thread in a channel or group. */
    @Test fun bothReportedActionListsForwardAndReplyByConversationKind() {
        val before = BridgeState.forwarded
        listOf("D12345678", "C12345678", "G12345678").forEach { shortcut ->
            listOf(true, false).forEach { withMarkRead ->
                val key = "$shortcut-$withMarkRead"
                val text = "Synthetic message $key"
                val source = reportedMessage(key, shortcut, withMarkRead, text)
                listener.onNotificationPosted(source)
                val copy = manager.allNotifications.single()
                assertEquals("car_messages", copy.channelId)
                assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(copy.channelId).importance)
                val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(copy)!!
                val dm = shortcut.startsWith("D")
                // The car reads Slack's message only, with no Flack notice after it (Joe's car test, Dec. 14, 2026).
                assertEquals(text, style.messages.single().text.toString())
                val reply = carReply(copy)
                if (dm) {
                    assertEquals(app.getString(R.string.reply_conversation_label), reply.title.toString())
                } else {
                    assertEquals("Paper room · thread", style.conversationTitle.toString())
                    assertEquals(app.getString(R.string.reply_thread_label), reply.title.toString())
                }
                dictate(reply, "Reply for $key")
                val sent = slackReplies().last()
                assertEquals(if (dm) key else "$key-thread", sent.getStringExtra("conversation"))
                val resultKey = if (dm) SyntheticSlack.REPLY_KEY else "thread_text"
                assertEquals("Reply for $key", RemoteInput.getResultsFromIntent(sent)!!.getCharSequence(resultKey).toString())
                listener.onNotificationRemoved(source)
            }
        }
        assertEquals(before + 6, BridgeState.forwarded)
        assertEquals(6, slackReplies().size)
        assertTrue(BridgeState.copyDiagnostics().contains("outcome=POSTED; channel=car_messages"))
    }

    @Test fun anEarlierThreadTimestampSelectsOnlySlacksThreadAction() {
        val source = reportedMessage("thread", timestampStartMillis = 1_700_000_001_000)
        source.notification.extras.putString("com.Slack.thread_ts", "1700000000.000000")
        listener.onNotificationPosted(source)
        val copy = manager.allNotifications.single()
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(copy)!!
        assertEquals("Paper room · thread", style.conversationTitle.toString())
        dictate(carReply(copy), "Thread response")
        val sent = slackReplies().single()
        assertEquals("thread-thread", sent.getStringExtra("conversation"))
        assertEquals("Thread response", RemoteInput.getResultsFromIntent(sent)!!.getCharSequence("thread_text").toString())
    }

    /** Slack's notification keeps earlier lines; the car reads only what it has not read (0.3.11 report, #95). */
    @Test fun laterMessagesUnderTheSameSlackKeyPostFreshEntriesWithOnlyTheNewMessage() {
        val before = BridgeState.forwarded
        val messages = listOf("First test message", "Second test message", "Third test message")
        val postedIds = messages.mapIndexed { index, text ->
            val child = reportedMessage("channel-child", text = text,
                history = messages.take(index).map { "Riley Example" to it })
            val matching = reportedMessage("channel-summary", text = text,
                history = messages.take(index).map { "Riley Example" to it })
            val summary = Notification.Builder.recoverBuilder(app, matching.notification)
                .setGroupSummary(true).setShortcutId(null).build()
            listener.onNotificationPosted(child)
            val copy = nm.activeNotifications.single()
            assertEquals(0, copy.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE)
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(copy.notification)!!
            assertTrue(style.messages.single().text.toString().startsWith(text))
            carReply(copy.notification)
            listener.onNotificationPosted(SyntheticSlack.statusBar(summary, "channel-summary"))
            listener.onNotificationPosted(child)
            val after = nm.activeNotifications.single()
            assertEquals(copy.id, after.id)
            val kept = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(after.notification)!!
            assertTrue(kept.messages.single().text.toString().startsWith(text))
            copy.id
        }
        assertEquals(messages.size, postedIds.toSet().size)
        assertEquals(before + messages.size, BridgeState.forwarded)
        // Slack removes its notification: the messages are cleared, but the next entry still reads only the new line.
        val fourth = reportedMessage("channel-child", text = "Fourth test message", history = messages.map { "Riley Example" to it })
        listener.onNotificationRemoved(fourth)
        listener.onNotificationPosted(fourth)
        val copies = TestReport.build(app).substringAfter("Recent copies (last 20):").lines().filter { it.trimStart().startsWith("Copy ") }
        assertEquals(
            listOf(
                "shown 1, over limit 0, left out 1, record KEPT",
                "shown 1, over limit 0, left out 2, record KEPT",
                "shown 1, over limit 0, left out 3, record CLEARED",
            ),
            copies.takeLast(3).map { it.substringAfter(": shown ").let { counts -> "shown $counts" } },
        )
        listOf("Riley", "test message").forEach { assertFalse(it, copies.joinToString().contains(it)) }
    }

    /** Leaving the car clears the shown messages. Lines the car read stay unread; a line that arrived meanwhile is new. */
    @Test fun afterTheCarReconnectsOnlyLinesTheCarHasNotReadAreRead() {
        fun texts() = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(manager.allNotifications.single())!!
            .messages.map { it.text.toString() }
        fun message(vararg lines: String) = reportedMessage("dm-reconnect", "D12345678", text = lines.last(),
            history = lines.dropLast(1).map { "Riley Example" to it })
        listener.onNotificationPosted(message("First line"))
        listener.onCarConnectionChanged(false)
        listener.onNotificationPosted(message("First line", "Second line"))
        listener.onCarConnectionChanged(true)
        assertEquals(0, manager.size())
        listener.onNotificationPosted(message("First line", "Second line", "Third line"))
        assertEquals(listOf("Second line", "Third line"), texts())
        listener.onNotificationPosted(message("First line", "Second line", "Third line", "Fourth line"))
        assertEquals(listOf("Fourth line"), texts())
        // Android can replace the listener while the process lives on.
        BridgeState.forgetShown()
        BridgeState.registry.clear()
        nm.cancelAll()
        listener = Robolectric.buildService(SlackListenerService::class.java).create().get()
        listener.onNotificationPosted(message("First line", "Second line", "Third line", "Fourth line", "Fifth line"))
        assertEquals(listOf("Fifth line"), texts())
    }

    @Test fun aLineAtTheSameTimeAsTheLastOneReadIsStillNew() {
        fun line(text: String, time: Long) = tech.amditis.flack.core.Message("Riley Example", false, text, time)
        val (read, sameTime, later) = listOf(line("Read", 1_000L), line("Same time", 1_000L), line("Later", 2_000L))
        BridgeState.rememberShown("same-time", 1, listOf(read))
        BridgeState.forgetShown("same-time")
        assertEquals(listOf(sameTime, later), BridgeState.unshownMessages("same-time", 2, listOf(read, sameTime, later)))
    }

    /**
     * Slack's summary for one message, carrying that message's own actions (0.3.8 field report).
     * recoverBuilder changes the notification it is given, so build from a copy.
     */
    private fun summaryOf(child: StatusBarNotification, key: String = "channel-summary") = SyntheticSlack.statusBar(
        Notification.Builder.recoverBuilder(app, child.notification.clone()).setGroupSummary(true).setShortcutId(null).build(), key)

    @Test fun aSummaryWithTheSameMessageAndActionsKeepsTheChildReply() {
        val ambiguousBefore = BridgeState.ambiguous
        val child = reportedMessage("channel-child", text = "Synthetic shared-action message")
        listener.onNotificationPosted(child)
        listener.onNotificationPosted(summaryOf(child))
        val copy = manager.allNotifications.single()
        assertEquals(app.getString(R.string.reply_thread_label), carReply(copy).title.toString())
        dictate(carReply(copy), "Shared action response")
        val sent = slackReplies().single()
        assertEquals("channel-child-thread", sent.getStringExtra("conversation"))
        assertEquals(ambiguousBefore, BridgeState.ambiguous)
    }

    /** A one-to-one DM has no conversation title (0.3.11 report, #95); its conversation ID names it. */
    @Test fun aDmSummaryWithTheSameConversationIdMessageAndActionsKeepsTheChildReply() {
        val ambiguousBefore = BridgeState.ambiguous
        val child = reportedMessage("dm-child", "D12345678", text = "Synthetic DM shared-action message")
        listener.onNotificationPosted(child)
        val summary = Notification.Builder.recoverBuilder(app, child.notification.clone()).setGroupSummary(true).build()
        listener.onNotificationPosted(SyntheticSlack.statusBar(summary, "dm-summary"))
        val copy = manager.allNotifications.single()
        assertEquals(app.getString(R.string.reply_conversation_label), carReply(copy).title.toString())
        dictate(carReply(copy), "DM shared action response")
        assertEquals(listOf("dm-child"), slackReplies().map { it.getStringExtra("conversation") })
        assertEquals(ambiguousBefore, BridgeState.ambiguous)
    }

    /** A display name or sender key is not a destination: two DMs can share them, the text and the time. */
    @Test fun aSameMessageDmSummaryWithoutAConversationIdStillDisablesTheSharedReply() {
        val child = reportedMessage("dm-child", "D12345678", text = "Synthetic DM message")
        listener.onNotificationPosted(child)
        listener.onNotificationPosted(summaryOf(child, "dm-summary"))
        val copy = manager.allNotifications.single()
        assertEquals(app.getString(R.string.reply_unavailable_label), carReply(copy).title.toString())
        dictate(carReply(copy), "Do not send")
        assertTrue(slackReplies().isEmpty())
        // The next car report shows which ID shape Slack's DM summary carried, never a value.
        val report = BridgeState.diagnostics()
        assertTrue(report.contains("message=DM with summary=MISSING; IDs missing; same message: "))
        assertFalse(report.contains("D12345678"))
        assertFalse(report.contains("Synthetic DM message"))
    }

    /** Slack's DM summary has no shortcut ID (0.3.12 report, #95); an exact extras value may carry the DM ID. */
    private fun dmSummaryWithExtrasId(child: StatusBarNotification, dmId: String) = SyntheticSlack.statusBar(
        Notification.Builder.recoverBuilder(app, child.notification.clone()).setGroupSummary(true).setShortcutId(null)
            .addExtras(android.os.Bundle().apply { putString("synthetic.extra.channel", dmId) }).build(), "dm-summary")

    @Test fun aDmSummaryWithTheChildsIdInAnExtraKeepsTheChildReply() {
        val ambiguousBefore = BridgeState.ambiguous
        val child = reportedMessage("dm-child", "D12345678", text = "Synthetic DM extras message")
        listener.onNotificationPosted(child)
        listener.onNotificationPosted(dmSummaryWithExtrasId(child, "D12345678"))
        val copy = manager.allNotifications.single()
        assertEquals(app.getString(R.string.reply_conversation_label), carReply(copy).title.toString())
        dictate(carReply(copy), "DM extras response")
        assertEquals(listOf("dm-child"), slackReplies().map { it.getStringExtra("conversation") })
        assertEquals(ambiguousBefore, BridgeState.ambiguous)
    }

    @Test fun aDmSummaryWithAnotherIdInAnExtraStillDisablesTheSharedReply() {
        val child = reportedMessage("dm-child", "D12345678", text = "Synthetic DM other-extras message")
        listener.onNotificationPosted(child)
        listener.onNotificationPosted(dmSummaryWithExtrasId(child, "D87654321"))
        manager.allNotifications.forEach { copy ->
            assertEquals(app.getString(R.string.reply_unavailable_label), carReply(copy).title.toString())
            dictate(carReply(copy), "Do not send")
        }
        assertTrue(slackReplies().isEmpty())
    }

    /** [source] with the action list of the reports, where Reply is [reply] and the other two belong to the message. */
    private fun withReply(source: StatusBarNotification, reply: String, extras: Map<String, String> = emptyMap()): StatusBarNotification {
        val plain = source.notification.actions.last()
        val shared = Notification.Action.Builder(null, plain.title, SyntheticSlack.replyIntent(app, reply))
            .addRemoteInput(plain.remoteInputs.single()).addExtras(plain.extras).setSemanticAction(0).build()
        source.notification.actions = source.notification.actions.dropLast(1).toTypedArray() + shared
        extras.forEach { (key, value) -> source.notification.extras.putString(key, value) }
        return source
    }

    private fun driveExtras(channel: String) = mapOf("com.slack.channel_id" to channel, "com.slack.team_id" to "T12345678")

    /** Slack updates the child first, so its summary still shows the message before it (#95). */
    @Test fun theNextDmMessageKeepsItsReplyWhileTheSummaryShowsTheOneBefore() {
        val ambiguousBefore = BridgeState.ambiguous
        fun child(text: String, time: Long) = withReply(
            reportedMessage("dm-child", "D12345678", text = text, timestampStartMillis = time), "dm-reply", driveExtras("D12345678"))
        val first = child("Synthetic first DM message", 1_000L)
        listener.onNotificationPosted(first)
        listener.onNotificationPosted(summaryOf(first, "dm-summary"))
        val second = child("Synthetic second DM message", 5_000L)
        listener.onNotificationPosted(second)
        // Slack can also repeat the older summary after the new message.
        listener.onNotificationPosted(summaryOf(first, "dm-summary"))
        assertEquals(app.getString(R.string.reply_conversation_label), carReply(manager.allNotifications.single()).title.toString())
        listener.onNotificationPosted(summaryOf(second, "dm-summary"))
        val reply = carReply(manager.allNotifications.single())
        assertEquals(app.getString(R.string.reply_conversation_label), reply.title.toString())
        dictate(reply, "Second message response")
        assertEquals(listOf("dm-reply"), slackReplies().map { it.getStringExtra("conversation") })
        assertEquals(ambiguousBefore, BridgeState.ambiguous)
    }

    private fun twoSharing(first: StatusBarNotification, second: StatusBarNotification): List<String> {
        listOf(first, second).forEach(listener::onNotificationPosted)
        return manager.allNotifications.map { carReply(it) }.onEach { dictate(it, "Shared reply") }.map { it.title.toString() }
    }

    @Test fun twoNotificationsInOneDmMayShareSlacksReply() {
        val labels = twoSharing(
            withReply(reportedMessage("dm-one", "D12345678", text = "Synthetic one"), "dm-reply"),
            withReply(reportedMessage("dm-two", "D12345678", text = "Synthetic two", timestampStartMillis = 5_000L), "dm-reply"))
        assertEquals(List(2) { app.getString(R.string.reply_conversation_label) }, labels)
        assertEquals(listOf("dm-reply", "dm-reply"), slackReplies().map { it.getStringExtra("conversation") })
    }

    @Test fun twoDmsThatShareSlacksReplySendNothing() {
        val labels = twoSharing(
            withReply(reportedMessage("dm-one", "D12345678", text = "Synthetic one"), "dm-reply"),
            withReply(reportedMessage("dm-two", "D87654321", text = "Synthetic two", timestampStartMillis = 5_000L), "dm-reply"))
        assertEquals(List(2) { app.getString(R.string.reply_unavailable_label) }, labels)
        assertTrue(slackReplies().isEmpty())
        assertTrue(BridgeState.diagnostics().contains("message=DM with message=DM; IDs different; different message: "))
    }

    @Test fun oneDmIdInTwoWorkspacesDoesNotShareSlacksReply() {
        val labels = twoSharing(
            withReply(reportedMessage("dm-one", "D12345678", text = "Synthetic one"), "dm-reply", mapOf("com.slack.team_id" to "T12345678")),
            withReply(reportedMessage("dm-two", "D12345678", text = "Synthetic two", timestampStartMillis = 5_000L), "dm-reply",
                mapOf("com.slack.team_id" to "T87654321")))
        assertEquals(List(2) { app.getString(R.string.reply_unavailable_label) }, labels)
        assertTrue(slackReplies().isEmpty())
    }

    /** A copy without a workspace ID cannot stay usable when two others show that the action has two workspaces. */
    @Test fun aCopyWithoutAWorkspaceCannotKeepAReplyThatTwoWorkspacesHold() {
        val copies = listOf("T12345678", null, "T87654321").mapIndexed { index, team ->
            withReply(reportedMessage("dm-$index", "D12345678", text = "Synthetic $index", timestampStartMillis = 1_000L * (index + 1)),
                "dm-reply", team?.let { mapOf("com.slack.team_id" to it) }.orEmpty())
        }
        copies.forEach(listener::onNotificationPosted)
        val replies = manager.allNotifications.map { carReply(it) }
        assertEquals(3, replies.size)
        replies.forEach { dictate(it, "Do not send") }
        assertTrue(slackReplies().isEmpty())
        // The conflict outlives the notification that showed it.
        listener.onNotificationRemoved(copies[2])
        listener.onNotificationPosted(withReply(reportedMessage("dm-3", "D12345678", text = "Synthetic 3", timestampStartMillis = 9_000L),
            "dm-reply", mapOf("com.slack.team_id" to "T12345678")))
        assertFalse(BridgeState.registry.findBinding { it.notificationKey == "dm-3" }!!.canReply)
    }

    /** The thread copy uses its own thread action. The main copy's Reply stays off, because the thread copy also holds it. */
    @Test fun aDmThreadThatHoldsTheMainReplyTurnsOnlyTheMainReplyOff() {
        val main = withReply(reportedMessage("dm-main", "D12345678", text = "Synthetic main"), "dm-reply")
        val thread = withReply(reportedMessage("dm-thread", "D12345678", text = "Synthetic thread", timestampStartMillis = 1_700_000_100_000L),
            "dm-reply", mapOf("com.slack.thread_ts" to "1700000000.000100"))
        val labels = twoSharing(main, thread)
        assertEquals(setOf(app.getString(R.string.reply_unavailable_label), app.getString(R.string.reply_thread_label)), labels.toSet())
        assertEquals(listOf("dm-thread-thread"), slackReplies().map { it.getStringExtra("conversation") })
        assertTrue(BridgeState.diagnostics().contains("message=DM with thread=DM; IDs same; different message: "))
    }

    @Test fun aSummaryPostedFirstWithTheSameActionsKeepsTheChildReply() {
        val child = reportedMessage("channel-child", text = "Synthetic summary-first message")
        listener.onNotificationPosted(summaryOf(child))
        assertEquals("summary copy", 1, manager.size())
        listener.onNotificationPosted(child)
        assertEquals("child takes over the summary copy", 1, manager.size())
        assertTrue(BridgeState.filterDiagnostics().contains("row=CHILD_REPLACES_SUMMARY"))
        assertNull(BridgeState.registry.findBinding { it.notificationKey == "channel-summary" })
        val childBinding = BridgeState.registry.findBinding { it.notificationKey == "channel-child" }
        assertNotNull(childBinding)
        assertNotNull(childBinding!!.action)
        val copy = manager.allNotifications.single()
        assertEquals(app.getString(R.string.reply_thread_label), carReply(copy).title.toString())
        dictate(carReply(copy), "Summary-first response")
        assertEquals(listOf("channel-child-thread"), slackReplies().map { it.getStringExtra("conversation") })
    }

    @Test fun aSummaryOfAnotherMessageWithTheSameActionStillDisablesTheReply() {
        val child = reportedMessage("channel-child", text = "Synthetic first message")
        listener.onNotificationPosted(child)
        val other = reportedMessage("channel-child", text = "Synthetic different message", timestampStartMillis = 5_000L)
        listener.onNotificationPosted(summaryOf(other))
        val copy = manager.allNotifications.single { copy ->
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(copy)?.messages?.last()?.text
                ?.startsWith("Synthetic first message") == true
        }
        assertEquals(app.getString(R.string.reply_unavailable_label), carReply(copy).title.toString())
        dictate(carReply(copy), "Do not send")
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun aSameMessageSummaryWithAnotherTitleStillDisablesTheSharedReply() {
        val child = reportedMessage("channel-child", text = "Synthetic retitled message")
        listener.onNotificationPosted(child)
        val retitled = Notification.Builder.recoverBuilder(app, child.notification.clone()).setGroupSummary(true).setShortcutId(null)
            .setStyle(Notification.MessagingStyle(android.app.Person.Builder().setName("Me").build())
                .setConversationTitle("Other room").setGroupConversation(true)
                .addMessage("Synthetic retitled message", 1_000L, android.app.Person.Builder().setName("Riley Example").build()))
            .build()
        listener.onNotificationPosted(SyntheticSlack.statusBar(retitled, "channel-summary"))
        val copy = manager.allNotifications.single { copy ->
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(copy)?.conversationTitle == "Paper room · thread"
        }
        assertEquals(app.getString(R.string.reply_unavailable_label), carReply(copy).title.toString())
        dictate(carReply(copy), "Do not send")
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun aThreadMarkerWithoutATimestampInADmUsesSlacksThreadActionAndTheReportSaysWhyWithoutItsValue() {
        val source = reportedMessage("marked", "D12345678", timestampStartMillis = 1_700_000_001_000)
        source.notification.extras.putString("com.Slack.thread_id", "Synthetic thread name")
        source.notification.extras.putLong("com.Slack.thread_ts", 1_700_000_000L)
        listener.onNotificationPosted(source)
        val copy = manager.allNotifications.single()
        assertEquals(app.getString(R.string.reply_thread_label), carReply(copy).title.toString())
        dictate(carReply(copy), "Marked response")
        assertEquals(listOf("marked-thread"), slackReplies().map { it.getStringExtra("conversation") })
        val report = BridgeState.filterDiagnostics()
        assertTrue(report.contains("threadKeys=com.Slack.thread_id (text),com.Slack.thread_ts (not text)"))
        assertFalse(report.contains("Synthetic thread name"))
        assertTrue(BridgeState.routeFieldProbe.report().contains("route=ELIGIBLE(PAIR_MARKER_THREAD)"))
        // BridgeState counts are process-wide, so other tests may add to this one.
        assertTrue(Regex("Slack reply actions offered, by the rule that chose them:\n(  .*\n)*  PAIR_MARKER_THREAD: [1-9]").containsMatchIn(TestReport.build(app)))
    }

    /**
     * Field shapes from the Dec. 14, 2026 drive report: com.slack.channel_id, team_id and
     * notification_id on every message, and com.slack.thread_ts on thread messages only.
     * A DM thread now uses Slack's thread action; channels, group DMs and top-level DMs
     * keep the action they used before.
     */
    @Test fun theDriveReportsLowercaseThreadTimestampRoutesADmThreadAndLeavesOtherRoutesAlone() {
        fun drive(key: String, channel: String, threadTs: String?): StatusBarNotification =
            reportedMessage(key, channel, text = "Synthetic message $key", timestampStartMillis = 1_700_000_100_000L).also { source ->
                source.notification.extras.putString("com.slack.channel_id", channel)
                source.notification.extras.putString("com.slack.team_id", "T12345678")
                source.notification.extras.putString("com.slack.notification_id", "N12345678")
                threadTs?.let { source.notification.extras.putString("com.slack.thread_ts", it) }
            }
        listOf(
            Triple("D12345678", true, "dm-thread-thread"),
            Triple("D12345678", false, "dm-top"),
            Triple("C12345678", true, "channel-thread-thread"),
            Triple("C12345678", false, "channel-top-thread"),
            Triple("G12345678", true, "group-thread-thread"),
            Triple("G12345678", false, "group-top-thread"),
        ).forEach { (channel, thread, expected) ->
            val key = expected.removeSuffix("-thread")
            val source = drive(key, channel, if (thread) "1700000000.000100" else null)
            listener.onNotificationPosted(source)
            val reply = carReply(manager.allNotifications.singleOrNull() ?: error("No car copy for $key"))
            val threadAction = expected.endsWith("-thread")
            assertEquals(key, app.getString(if (threadAction) R.string.reply_thread_label else R.string.reply_conversation_label),
                reply.title.toString())
            dictate(reply, "Reply for $key")
            assertEquals(key, expected, slackReplies().last().getStringExtra("conversation"))
            listener.onNotificationRemoved(source)
        }
        assertTrue(BridgeState.filterDiagnostics().contains("threadKeys=com.slack.thread_ts (earlier than message by over 2s)"))
    }

    /** Conversation fields the filter cannot classify still use Slack's thread action (#73 ruling). */
    @Test fun thePairInAnUnknownConversationFormatRepliesInThread() {
        listOf(Triple("U12345678", true, "unknown-id"), Triple("C12345678", false, "channel-not-group"),
            Triple("D12345678", true, "dm-id-group-flag")).forEach { (shortcut, group, key) ->
            val source = reportedMessage(key, shortcut, group = group)
            listener.onNotificationPosted(source)
            assertTrue(BridgeState.filterDiagnostics().lines().last { "row=" in it }.contains("row=UNKNOWN_READ_ONLY"))
            val copy = manager.allNotifications.single()
            val reply = carReply(copy)
            assertEquals(app.getString(R.string.reply_thread_label), reply.title.toString())
            dictate(reply, "Reply for $key")
            assertEquals("$key-thread", slackReplies().last().getStringExtra("conversation"))
            listener.onNotificationRemoved(source)
        }
        assertEquals(3, slackReplies().size)
    }

    @Test fun anUnknownAndroidFormatStillForwardsReadableTextWithoutAnAction() {
        val source = Notification.Builder(app, "slack")
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setContentTitle("Paper room")
            .setContentText("Synthetic plain text with a new reply action")
            .addAction(Notification.Action.Builder(null, "New action", SyntheticSlack.replyIntent(app, "new-format"))
                .addRemoteInput(android.app.RemoteInput.Builder("new_input").build()).setSemanticAction(0).build())
            .build()
        listener.onNotificationPosted(SyntheticSlack.statusBar(source, "new-format"))
        shadowOf(Looper.getMainLooper()).idle()
        val copy = manager.allNotifications.single()
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(copy)!!
        assertTrue(style.messages.single().text.toString().startsWith("Synthetic plain text with a new reply action"))
        assertTrue(copy.actions.orEmpty().isEmpty())
        assertEquals(app.getString(R.string.reply_unavailable_label), carReply(copy).title.toString())
        dictate(carReply(copy), "Do not send")
        assertTrue(slackReplies().isEmpty())
        val status = manager.allNotifications.single { it !== copy && it.extras.getCharSequence(Notification.EXTRA_TEXT) ==
            app.getString(R.string.car_reply_status_unavailable) }
        carReply(status)
    }

    @Test fun aForwardDecisionWithPostingDisabledReportsTheDropWithoutACopy() {
        manager.setNotificationsEnabled(false)
        val before = BridgeState.forwarded
        listener.onNotificationPosted(reportedMessage("disabled"))
        assertEquals(before, BridgeState.forwarded)
        assertEquals(0, manager.size())
        assertTrue(BridgeState.filterDiagnostics().contains("row=MESSAGE; action=FORWARD"))
        assertTrue(BridgeState.copyDiagnostics().contains("outcome=NOTIFICATIONS_DISABLED; channel=car_messages"))
        assertTrue(BridgeState.copyDiagnostics().contains("areNotificationsEnabled=false"))
        val activity = Robolectric.buildActivity(StatusActivity::class.java).setup()
        val line = activity.get().findViewById<TextView>(R.id.post_failure)
        assertEquals(View.VISIBLE, line.visibility)
        assertEquals(activity.get().getString(R.string.post_disabled), line.text.toString())
        manager.setNotificationsEnabled(true)
        listener.onNotificationPosted(reportedMessage("enabled-new-message"))
        assertEquals(before + 1, BridgeState.forwarded)
        assertEquals(View.GONE, line.visibility)
        activity.pause().stop().destroy()
    }

    @Test fun aForwardDecisionWithABlockedChannelReportsTheDropAndPreservesTheBlock() {
        nm.createNotificationChannel(NotificationChannel("car_messages", "Car copies", NotificationManager.IMPORTANCE_NONE))
        val before = BridgeState.forwarded
        listener.onNotificationPosted(reportedMessage("blocked"))
        assertEquals(before, BridgeState.forwarded)
        assertEquals(0, manager.size())
        assertEquals(NotificationManager.IMPORTANCE_NONE, nm.getNotificationChannel("car_messages").importance)
        assertTrue(BridgeState.copyDiagnostics().contains("outcome=CHANNEL_BLOCKED; channel=car_messages"))
        assertTrue(BridgeState.copyDiagnostics().contains("importance=0; channelBlocked=true"))
    }

    @Test fun aBlockedChannelGroupIsReportedAndNeverCountedAsForwarded() {
        val group = NotificationChannelGroup("synthetic-group", "Car copies")
        ReflectionHelpers.setField(group, "mBlocked", true)
        nm.createNotificationChannelGroup(group)
        nm.createNotificationChannel(NotificationChannel("car_messages", "Car copies", NotificationManager.IMPORTANCE_HIGH)
            .apply { this.group = group.id })
        val before = BridgeState.forwarded
        listener.onNotificationPosted(reportedMessage("group-blocked"))
        assertEquals(before, BridgeState.forwarded)
        assertEquals(0, manager.size())
        val report = BridgeState.copyDiagnostics()
        assertTrue(report.contains("outcome=CHANNEL_GROUP_BLOCKED; channel=car_messages"))
        assertTrue(report.contains("groupBlocked=true"))
    }

    @Test
    @Config(shadows = [RejectPost::class])
    fun aRejectedSystemPostIsReportedWithoutCountingACopyOrLeakingTheException() {
        val before = BridgeState.forwarded
        listener.onNotificationPosted(reportedMessage("rejected"))
        assertEquals(before, BridgeState.forwarded)
        assertEquals(0, manager.size())
        val report = TestReport.build(app)
        assertTrue(report.contains("outcome=SECURITY_EXCEPTION; channel=car_messages"))
        assertTrue(report.contains("exceptionClass=SecurityException"))
        assertFalse(report.contains("private exception detail"))
    }

    @Test fun failedPostDiagnosticsRetainOnlyTwentyContentFreeAttempts() {
        manager.setNotificationsEnabled(false)
        repeat(25) { listener.onNotificationPosted(reportedMessage("private-source-$it")) }
        val report = TestReport.build(app)
        val attempts = report.substringAfter("Copy post attempts (last 20):").substringBefore("Recent copies (last 20):")
        assertEquals(20, attempts.lines().count { it.trim().startsWith("outcome=") })
        assertTrue(report.length <= 20_000)
        listOf("private-source", "Lunch at noon", "Riley Example", "C12345678", "D12345678").forEach {
            assertFalse(report.contains(it))
        }
    }

    @Implements(NotificationManager::class)
    class RejectPost : ShadowNotificationManager() {
        @Implementation
        override fun notify(tag: String?, id: Int, notification: Notification) {
            throw SecurityException("private exception detail")
        }
    }
}
