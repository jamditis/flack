package tech.amditis.flack

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tech.amditis.flack.core.ApiDestination
import tech.amditis.flack.core.ApiReadOnlyReason
import tech.amditis.flack.core.ApiRoute
import tech.amditis.flack.core.ConsumeResult
import java.util.concurrent.Executor

/**
 * The Android path end to end, with a synthetic Slack: listener -> car copy ->
 * car reply -> Slack's action. Invented people and text only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CarPathTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private lateinit var listener: SlackListenerService

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("bridge", Application.MODE_PRIVATE).edit().clear().commit()
        BridgeState.registry.clear()
        BridgeState.setEnabled(app, true)
        BridgeState.setCarOnly(app, true)
        listener = Robolectric.buildService(SlackListenerService::class.java).create().get()
        listener.onCarConnectionChanged(true)
    }

    @After fun tearDown() {
        BridgeState.setEnabled(app, false)
        BridgeState.carConnected = false
        BridgeState.registry.clear()
    }

    @Test fun aRefusedReplyStillUpdatesTheCarCopy() {
        post(SyntheticSlack.dm(app))
        val before = carCopy()
        replyFromCar("   ")
        // Reposted so Android Auto stops waiting; the token was not used, so reply stays.
        assertNotSame(before, carCopy())
        assertNotNull(replyAction())
    }

    @Test fun aBlockedCarChannelIsNotCountedAsForwarded() {
        BridgeState.setHidePhoneCopies(app, false)
        CarNotificationPublisher.ensureChannel(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val channel = nm.getNotificationChannel("car_messages")
        channel.importance = NotificationManager.IMPORTANCE_NONE
        nm.createNotificationChannel(channel)
        val before = BridgeState.forwarded
        post(SyntheticSlack.dm(app))
        assertEquals(before, BridgeState.forwarded)
    }

    @Test fun aRedactedSensitiveNotificationIsRefused() {
        // Android 15 gives untrusted listeners a copy with one message from a nameless sender.
        post(SyntheticSlack.dm(app, sender = "", text = "Sensitive notification content hidden"))
        assertEquals(0, manager.size())
    }

    @Test fun theTestReportNeverContainsMessageTextOrNames() {
        post(SyntheticSlack.dm(app, sender = "Riley Example", text = "Meet at the blue door at six"))
        replyFromCar("Bringing snacks")
        val report = TestReport.build(app)
        assertFalse(report.contains("blue door"))
        assertFalse(report.contains("Riley"))
        assertFalse(report.contains("snacks"))
        assertFalse(report.contains("com.Slack|42"))
        assertTrue(report.contains("Forwarded to the car: "))
        assertTrue(report.contains("Notification access: "))
    }

    @Test fun theTestReportIncludesAmbiguousActionShapesWithoutConversationContent() {
        // A full field-probe history must not crowd out the actual reply action shapes.
        repeat(20) { n ->
            BridgeState.routeFieldProbe.record("ELIGIBLE", true,
                tech.amditis.flack.core.RouteFields(extras = (1..30).map { key ->
                    "synthetic_field_$key" to "C0PAPER00$n 1700000000.123456"
                }), tech.amditis.flack.core.ProbeContext("Synthetic room", "Synthetic sender", n.toLong()))
        }
        post(SyntheticSlack.dm(app, sender = "Secret Example", text = "Private meeting at six",
            extraReply = SyntheticSlack.replyIntent(app, "secret-thread")))
        val report = TestReport.build(app)
        assertTrue(report.contains("Multiple reply action diagnostics"))
        assertTrue(report.contains("title=Reply in thread"))
        assertTrue(report.contains("resultKeys=[thread_text]"))
        assertTrue(report.contains("launchesActivity=false"))
        assertTrue(report.length <= tech.amditis.flack.core.REPORT_LIMIT)
        listOf("Secret Example", "Private meeting", "secret-thread", "com.Slack|42").forEach {
            assertFalse(report.contains(it))
        }
    }

    @Test fun nothingIsForwardedOutsideTheCar() {
        listener.onCarConnectionChanged(false)
        post(SyntheticSlack.dm(app))
        assertEquals(0, manager.size())
    }

    @Test fun leavingTheCarWithdrawsCopiesAndTheirTokens() {
        post(SyntheticSlack.dm(app))
        val held = replyAction()
        listener.onCarConnectionChanged(false)
        assertEquals(0, manager.size())
        fire(held, "Too late")
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun reconnectingDoesNotReplayWhatWasAlreadyForwarded() {
        val sbn = SyntheticSlack.dm(app)
        post(sbn)
        listener.onCarConnectionChanged(false)
        listener.onCarConnectionChanged(true)
        post(sbn)
        assertEquals(0, manager.size())
        post(SyntheticSlack.dm(app, text = "A new message"))
        assertEquals(1, manager.size())
    }

    @Test fun aMessageThatArrivedOutsideTheCarIsNotReplayedOnConnect() {
        listener.onCarConnectionChanged(false)
        val sbn = SyntheticSlack.dm(app)
        post(sbn)
        listener.onCarConnectionChanged(true)
        post(sbn)
        assertEquals(0, manager.size())
    }

    @Test fun baselineTitleActionAndHistoryUpdatesStayQuietUntilANewMessageArrives() {
        val before = BridgeState.forwarded
        listener.onCarConnectionChanged(false)
        post(SyntheticSlack.dm(app))
        listener.onCarConnectionChanged(true)
        val updatedAction = SyntheticSlack.replyIntent(app, "updated-dm-action")
        post(SyntheticSlack.dm(app, title = "Paper room", reply = updatedAction, shortcutId = "D0PAPER001").also {
            it.notification.extras.putString("test.workspace", "T0PAPER001")
        })
        post(SyntheticSlack.dm(app, title = "Paper room", reply = updatedAction,
            shortcutId = "D0PAPER001", extraMessages = listOf("Riley Example" to "Older paper plans"), timestampStartMillis = 999L).also {
            it.notification.extras.putString("test.workspace", "T0PAPER001")
        })
        assertEquals(0, manager.size())
        assertEquals(0, BridgeState.registry.bindingCount())
        assertEquals(before, BridgeState.forwarded)

        post(SyntheticSlack.dm(app, title = "Paper room", reply = updatedAction,
            text = "A new paper boat", timestampStartMillis = 1_001L))
        assertEquals(1, manager.size())
        assertEquals(before + 1, BridgeState.forwarded)
        replyFromCar("Ready to fold")
        assertEquals("updated-dm-action", slackReplies().single().getStringExtra("conversation"))
    }

    @Test fun matchingBaselineTextDoesNotHideAKnownConversationOrWorkspaceChange() {
        listOf("D0PAPER002" to "T0PAPER001", "D0PAPER001" to "T0PAPER002").forEachIndexed { index, (conversation, workspace) ->
            val key = "reused-key-$index"
            listener.onCarConnectionChanged(false)
            post(SyntheticSlack.dm(app, key = key, shortcutId = "D0PAPER001").also {
                it.notification.extras.putString("test.workspace", "T0PAPER001")
            })
            listener.onCarConnectionChanged(true)
            val before = BridgeState.forwarded
            val action = SyntheticSlack.replyIntent(app, "new-destination-$index")
            post(SyntheticSlack.dm(app, key = key, shortcutId = conversation, reply = action).also {
                it.notification.extras.putString("test.workspace", workspace)
            })
            assertEquals(1, manager.size())
            assertEquals(before + 1, BridgeState.forwarded)
            assertEquals(action, BridgeState.registry.findBinding { it.notificationKey == key }!!.action)
        }
    }

    @Test fun aPausedMessageDoesNotReturnWhenItsTitleChangesAfterResume() {
        post(SyntheticSlack.dm(app))
        val held = replyAction()
        val before = BridgeState.forwarded
        BridgeState.setEnabled(app, false)
        BridgeState.setEnabled(app, true)
        post(SyntheticSlack.dm(app, title = "Renamed paper room"))
        assertEquals(0, manager.size())
        assertEquals(before, BridgeState.forwarded)
        fire(held, "Expired reply")
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun recoveredBaselineUpdatesDoNotReplayMessagesFromBeforeTheListenerConnected() {
        listener.onListenerDisconnected()
        listener.activeSources = { arrayOf(SyntheticSlack.dm(app)) }
        listener.onListenerConnected()
        listener.onCarConnectionChanged(true)
        post(SyntheticSlack.dm(app, title = "Paper room"))
        assertEquals(0, manager.size())
        assertEquals(0, BridgeState.registry.bindingCount())
        post(SyntheticSlack.dm(app, title = "Paper room", text = "New plans after reconnect"))
        assertEquals(1, manager.size())
        listener.onListenerDisconnected()
    }

    @Test fun aBaselineActionUpdateDisablesTheSharedReplyOnAnActiveCopy() {
        listener.onCarConnectionChanged(false)
        post(SyntheticSlack.dm(app, key = "baseline", reply = SyntheticSlack.replyIntent(app, "old-op")))
        listener.onCarConnectionChanged(true)
        val shared = SyntheticSlack.replyIntent(app, "shared-op")
        post(SyntheticSlack.dm(app, key = "active", reply = shared, text = "A separate paper boat"))
        val held = replyAction()
        val before = BridgeState.forwarded
        post(SyntheticSlack.dm(app, key = "baseline", reply = shared))
        assertEquals(1, manager.size())
        assertEquals(before, BridgeState.forwarded)
        assertFalse(BridgeState.registry.findBinding { it.notificationKey == "active" }!!.canReply)
        assertNull(BridgeState.registry.findBinding { it.notificationKey == "baseline" })
        assertTrue(carCopy().actions.isNullOrEmpty())
        assertNotNull(quietReplyAction())
        fire(held, "Held reply")
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun aListenerDisconnectForgetsTheCarUntilTheNewObserverReports() {
        // CarConnection answers asynchronously after a reconnect, so a stale "connected"
        // must not let a message through before it does.
        listener.onListenerDisconnected()
        post(SyntheticSlack.dm(app))
        assertEquals(0, manager.size())
    }

    @Test fun turningCarOnlyOffForwardsWithoutACar() {
        listener.onCarConnectionChanged(false)
        BridgeState.setCarOnly(app, false)
        post(SyntheticSlack.dm(app))
        assertEquals(1, manager.size())
    }

    private fun post(sbn: StatusBarNotification) = listener.onNotificationPosted(sbn)

    private fun isReplyStatus(notification: Notification): Boolean =
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.conversationTitle?.toString() ==
            app.getString(R.string.car_reply_status_title)

    private fun carCopy() = manager.allNotifications.single { !isReplyStatus(it) }

    private fun assertReplyStatus(message: Int) {
        val notice = manager.allNotifications.single(::isReplyStatus)
        val text = app.getString(message)
        assertEquals(text, notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(text, NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notice)!!.messages.single().text.toString())
        val markRead = NotificationCompat.getInvisibleActions(notice)
            .single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ, markRead.semanticAction)
        CarActionReceiver().onReceive(app, shadowOf(markRead.actionIntent).savedIntent)
        assertTrue(manager.allNotifications.none(::isReplyStatus))
    }

    private fun replyAction() = carCopy().actions.single { it.remoteInputs?.isNotEmpty() == true }

    private fun quietReplyAction() = NotificationCompat.getInvisibleActions(carCopy())
        .single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY }

    /** Simulates Android Auto filling in a dictated reply and firing the car copy's reply action. */
    private fun replyFromCar(text: String) = fire(replyAction(), text)

    /** What Android does when a host fills in a RemoteInput and sends the action. */
    private fun fire(action: android.app.Notification.Action, text: String, receiver: CarActionReceiver = CarActionReceiver()) {
        val fill = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, fill, Bundle().apply { putCharSequence(CarNotificationPublisher.REPLY_KEY, text) })
        val delivered = Intent(shadowOf(action.actionIntent).savedIntent)
        delivered.fillIn(fill, 0)
        receiver.onReceive(app, delivered)
    }

    private fun fire(action: NotificationCompat.Action, text: String) {
        val fill = Intent()
        androidx.core.app.RemoteInput.addResultsToIntent(action.remoteInputs!!, fill,
            Bundle().apply { putCharSequence(CarNotificationPublisher.REPLY_KEY, text) })
        val delivered = Intent(shadowOf(action.actionIntent).savedIntent).apply { fillIn(fill, 0) }
        CarActionReceiver().onReceive(app, delivered)
    }

    private fun slackReplies() = shadowOf(app).broadcastIntents.filter { it.action == "test.slack.REPLY" }

    private fun reasonCount(reason: String) = Regex("  $reason: (\\d+)")
        .findAll(BridgeState.diagnostics()).sumOf { it.groupValues[1].toInt() }

    @Test fun aDirectMessageBecomesACarMessage() {
        post(SyntheticSlack.dm(app))
        val notification = carCopy()
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertEquals("Lunch at noon?", style.messages.single().text.toString())
        assertEquals(NotificationCompat.CATEGORY_MESSAGE, notification.category)
        val reply = NotificationCompat.getAction(notification, notification.actions.indexOf(replyAction()))!!
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_REPLY, reply.semanticAction)
        assertFalse(reply.showsUserInterface)
        assertFalse(replyAction().actionIntent.isImmutable)
        assertTrue(NotificationCompat.getInvisibleActions(notification).any { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ })
    }

    @Test fun aChannelWithOneSemanticReplyMeetsTheCarContractAndUsesThePhoneRoute() {
        post(SyntheticSlack.dm(app, key = "channel", title = "#paper-kites", isGroup = true,
            extraReply = SyntheticSlack.replyIntent(app, "thread"),
            replySemanticAction = NotificationCompat.Action.SEMANTIC_ACTION_REPLY,
            extraReplySemanticAction = NotificationCompat.Action.SEMANTIC_ACTION_NONE))
        val notification = carCopy()
        val reply = NotificationCompat.getAction(notification, notification.actions.indexOf(replyAction()))!!
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_REPLY, reply.semanticAction)
        assertFalse(reply.showsUserInterface)
        assertEquals(1, reply.remoteInputs!!.size)
        val read = NotificationCompat.getInvisibleActions(notification).single()
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ, read.semanticAction)
        assertFalse(read.showsUserInterface)
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertEquals("#paper-kites", style.conversationTitle.toString())
        assertTrue(TestReport.build(app).contains("title=Reply in thread"))
        replyFromCar("Synthetic reply")
        assertEquals("channel", slackReplies().single().getStringExtra("conversation"))
    }

    @Test fun everyKnownConversationTypeCanUseItsUniquePhoneNotificationReply() {
        SyntheticSlack.Kind.entries.filter { it != SyntheticSlack.Kind.UNKNOWN }.forEach { kind ->
            val source = SyntheticSlack.dm(app, key = kind.name, title = kind.title, isGroup = kind.group,
                extraReply = SyntheticSlack.replyIntent(app, "${kind.name}-other"),
                extraReplySemanticAction = NotificationCompat.Action.SEMANTIC_ACTION_NONE)
            post(source)
            assertNotNull(replyAction())
            assertTrue(NotificationCompat.getInvisibleActions(carCopy()).any { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ })
            replyFromCar("Synthetic reply for ${kind.name}")
            assertEquals(kind.name, slackReplies().last().getStringExtra("conversation"))
            listener.onNotificationRemoved(source)
            assertEquals(0, manager.size())
        }
    }

    @Test fun aUniqueSemanticThreadReplyNamesTheThreadAndKeepsItsOriginalRoute() {
        post(SyntheticSlack.dm(app, key = "channel", title = "#paper-kites", isGroup = true,
            extraReply = SyntheticSlack.replyIntent(app, "selected-thread"),
            replySemanticAction = NotificationCompat.Action.SEMANTIC_ACTION_NONE))
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(carCopy())!!
        assertEquals("#paper-kites · thread", style.conversationTitle.toString())
        replyFromCar("Synthetic thread reply")
        assertEquals("selected-thread", slackReplies().single().getStringExtra("conversation"))
        assertEquals("Synthetic thread reply", RemoteInput.getResultsFromIntent(slackReplies().single())!!.getCharSequence("thread_text").toString())
    }

    @Test fun disconnectClearsCopiesEvenWhenOutsideCarTestingIsEnabled() {
        BridgeState.setCarOnly(app, false)
        post(SyntheticSlack.dm(app))
        val held = replyAction()
        listener.onCarConnectionChanged(false)
        assertEquals(0, manager.size())
        fire(held, "Expired")
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun aCarReplyToAnUnroutableCopyGetsAnExplanationWithoutDispatch() {
        post(SyntheticSlack.dm(app, extraReply = SyntheticSlack.replyIntent(app, "ambiguous")))
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        val read = NotificationCompat.getInvisibleActions(carCopy())
            .single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ, read.semanticAction)
        assertFalse(read.showsUserInterface)
        fire(quietReplyAction(), "No verified destination")
        assertTrue(slackReplies().isEmpty())
        assertReplyStatus(R.string.car_reply_status_unavailable)
    }

    @Test fun twoSemanticChannelThreadRepliesStayReadOnlyEvenWithAnExplicitReplyLabel() {
        post(SyntheticSlack.dm(app, key = "thread", title = "Paper room thread", isGroup = true,
            extraReply = SyntheticSlack.replyIntent(app, "thread-reply"),
            replySemanticAction = NotificationCompat.Action.SEMANTIC_ACTION_REPLY,
            extraReplySemanticAction = NotificationCompat.Action.SEMANTIC_ACTION_REPLY))
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun newIncomingMessagesCanAlertAndOwnReplyUpdatesStayQuietWithoutAlteringTheSource() {
        BridgeState.setHidePhoneCopies(app, false)
        val source = SyntheticSlack.dm(app)
        val sourceFlags = source.notification.flags
        post(source)
        val notification = carCopy()
        assertEquals(0, notification.flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertEquals(Notification.GROUP_ALERT_ALL, notification.groupAlertBehavior)
        assertEquals("flack_car_messages", notification.group)
        assertEquals(sourceFlags, source.notification.flags)
        post(SyntheticSlack.dm(app, text = "Synthetic second incoming message"))
        assertEquals(1, manager.size())
        assertEquals(0, carCopy().flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertEquals(Notification.GROUP_ALERT_ALL, carCopy().groupAlertBehavior)
        replyFromCar("Synthetic reply")
        assertTrue(carCopy().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, carCopy().groupAlertBehavior)
        assertEquals(0, carCopy().defaults and (Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE))
        assertNull(carCopy().sound)
        assertNull(carCopy().vibrate)
    }

    @Test fun anOlderCurrentCopyStillCountsAsOpenedAfterDiagnosticHistoryEviction() {
        post(SyntheticSlack.dm(app, key = "oldest"))
        val read = NotificationCompat.getInvisibleActions(carCopy()).single()
        repeat(20) { index -> post(SyntheticSlack.dm(app, key = "new-$index")) }
        val before = BridgeState.acknowledged
        CarActionReceiver().onReceive(app, shadowOf(read.actionIntent).savedIntent)
        assertEquals(before + 1, BridgeState.acknowledged)
    }

    @Test fun alertingCopiesAreTheDefaultAndTheReportDoesNotClaimCarDisplay() {
        assertFalse(BridgeState.hidesPhoneCopies(app))
        post(SyntheticSlack.dm(app))
        assertEquals("car_messages", carCopy().channelId)
        val channel = app.getSystemService(NotificationManager::class.java).getNotificationChannel(carCopy().channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(0, carCopy().flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertEquals(Notification.GROUP_ALERT_ALL, carCopy().groupAlertBehavior)
        assertTrue(TestReport.build(app).contains("Quiet Flack copies on the phone: no"))
        assertTrue(TestReport.build(app).contains("channel=car_messages"))
        assertTrue(TestReport.build(app).contains("Android Auto display: Not reported by the host"))
        val read = NotificationCompat.getInvisibleActions(carCopy()).single()
        CarActionReceiver().onReceive(app, shadowOf(read.actionIntent).savedIntent)
        assertTrue(TestReport.build(app).contains("opened in Android Auto=true"))
    }

    @Test fun aSavedQuietChoiceUsesANewHighImportanceChannelAfterUpgrade() {
        val nm = app.getSystemService(NotificationManager::class.java)
        // Model an installed 0.3.2 channel and an explicitly saved on choice.
        nm.createNotificationChannel(NotificationChannel("car_messages_quiet", "Quiet copies", NotificationManager.IMPORTANCE_MIN))
        app.getSharedPreferences("bridge", Application.MODE_PRIVATE).edit().putBoolean("hide_phone_copies", true).commit()
        assertTrue(BridgeState.hidesPhoneCopies(app))
        val source = SyntheticSlack.dm(app)
        val sourceFlags = source.notification.flags
        post(source)
        assertEquals("car_messages_quiet_v2", carCopy().channelId)
        val channel = nm.getNotificationChannel(carCopy().channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertNull(nm.getNotificationChannel("car_messages_quiet"))
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertFalse(channel.canShowBadge())
        assertNull(carCopy().sound)
        assertNull(carCopy().vibrate)
        assertEquals(0, carCopy().defaults and (Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE))
        assertTrue(carCopy().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, carCopy().groupAlertBehavior)
        assertTrue(carCopy().actions.orEmpty().isEmpty())
        assertEquals(CarNotificationPublisher.REPLY_KEY, quietReplyAction().remoteInputs!!.single().resultKey)
        assertEquals(sourceFlags, source.notification.flags)
        assertTrue(TestReport.build(app).contains("channel=car_messages_quiet_v2"))
        CarNotificationPublisher.ensureChannel(app)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(channel.id).importance)
    }

    @Test fun anUpgradePreservesAnOldQuietChannelBlock() {
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("car_messages_quiet", "Quiet copies", NotificationManager.IMPORTANCE_NONE))
        app.getSharedPreferences("bridge", Application.MODE_PRIVATE).edit().putBoolean("hide_phone_copies", true).commit()
        val before = BridgeState.forwarded
        post(SyntheticSlack.dm(app))
        assertNull(nm.getNotificationChannel("car_messages_quiet"))
        assertEquals(NotificationManager.IMPORTANCE_NONE, nm.getNotificationChannel("car_messages_quiet_v2").importance)
        assertEquals(before, BridgeState.forwarded)
        assertEquals(0, manager.size())
        CarNotificationPublisher.ensureChannel(app)
        assertEquals(NotificationManager.IMPORTANCE_NONE, nm.getNotificationChannel("car_messages_quiet_v2").importance)
    }

    @Test fun aBlockedNewQuietChannelStaysBlockedAndIsNotCountedAsForwarded() {
        BridgeState.setHidePhoneCopies(app, true)
        CarNotificationPublisher.ensureChannel(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val channel = nm.getNotificationChannel("car_messages_quiet_v2")
        channel.importance = NotificationManager.IMPORTANCE_NONE
        nm.createNotificationChannel(channel)
        val before = BridgeState.forwarded
        post(SyntheticSlack.dm(app))
        assertEquals(NotificationManager.IMPORTANCE_NONE, nm.getNotificationChannel(channel.id).importance)
        assertEquals(before, BridgeState.forwarded)
        assertEquals(0, manager.size())
    }

    @Test fun switchingPhoneCopyModeClearsOldTokensAndUsesTheAlertChannelForNewMessages() {
        BridgeState.setHidePhoneCopies(app, true)
        post(SyntheticSlack.dm(app))
        val held = quietReplyAction()
        val activity = Robolectric.buildActivity(StatusActivity::class.java).setup().get()
        val toggle = activity.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.hide_phone_copies)
        assertTrue(toggle.isChecked)
        toggle.performClick()
        assertFalse(BridgeState.hidesPhoneCopies(app))
        assertEquals(0, manager.size())
        fire(held, "Expired")
        assertTrue(slackReplies().isEmpty())
        post(SyntheticSlack.dm(app, text = "Synthetic new message"))
        assertEquals("car_messages", carCopy().channelId)
        assertEquals(Notification.GROUP_ALERT_ALL, carCopy().groupAlertBehavior)
        assertTrue(TestReport.build(app).contains("channel=car_messages"))
        activity.recreate()
    }

    @Test fun silentCopiesKeepTheCarReplyAndFollowSlackRemovalAndDisconnect() {
        BridgeState.setHidePhoneCopies(app, true)
        val source = SyntheticSlack.dm(app)
        post(source)
        val held = quietReplyAction()
        fire(held, "First reply")
        fire(held, "Duplicate reply")
        assertEquals(1, slackReplies().size)
        assertReplyStatus(R.string.car_reply_status_used)
        assertEquals("First reply", RemoteInput.getResultsFromIntent(slackReplies().single())
            .getCharSequence(SyntheticSlack.REPLY_KEY).toString())
        listener.onNotificationRemoved(source)
        assertEquals(0, manager.size())

        post(SyntheticSlack.dm(app, text = "Another message"))
        val disconnected = quietReplyAction()
        listener.onCarConnectionChanged(false)
        assertEquals(0, manager.size())
        fire(disconnected, "Expired reply")
        assertEquals(1, slackReplies().size)
    }

    @Test fun otherAppsAreIgnored() {
        post(SyntheticSlack.dm(app, packageName = "com.example.chat"))
        assertEquals(0, manager.size())
    }

    @Test fun nothingIsForwardedWhileTheSwitchIsOff() {
        BridgeState.setEnabled(app, false)
        post(SyntheticSlack.dm(app))
        assertEquals(0, manager.size())
    }

    @Test fun aCarReplyReachesSlacksActionOnceUnderSlacksKey() {
        post(SyntheticSlack.dm(app))
        replyFromCar("On my way")
        val sent = slackReplies().single()
        val results = RemoteInput.getResultsFromIntent(sent)!!
        assertEquals("On my way", results.getCharSequence(SyntheticSlack.REPLY_KEY).toString())
        assertEquals(HandoffStatus.HANDED_TO_SLACK, BridgeState.lastHandoff)
    }

    @Test fun theCarCopyOffersOnlyLocalFeedbackAfterAReply() {
        post(SyntheticSlack.dm(app))
        val before = replyAction()
        replyFromCar("On my way")
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        fire(quietReplyAction(), "Again")
        assertEquals(1, slackReplies().size)
        assertReplyStatus(R.string.car_reply_status_used)
        // A repeated callback carrying the original interaction is also refused.
        fire(before, "Repeated callback")
        assertEquals(1, slackReplies().size)
    }

    @Test fun anEmptyReplySendsNothingAndKeepsTheToken() {
        post(SyntheticSlack.dm(app))
        replyFromCar("   ")
        assertTrue(slackReplies().isEmpty())
        replyFromCar("Yes")
        assertEquals(1, slackReplies().size)
    }

    @Test fun anOldInteractionCannotSpendANewGenerationsToken() {
        post(SyntheticSlack.dm(app, text = "First", reply = SyntheticSlack.replyIntent(app, "old-action")))
        val old = replyAction()
        post(SyntheticSlack.dm(app, text = "Second", reply = SyntheticSlack.replyIntent(app, "current-action")))
        assertNotEquals(old.actionIntent, replyAction().actionIntent)
        fire(old, "Late")
        assertTrue(slackReplies().isEmpty())
        assertReplyStatus(R.string.car_reply_status_expired)
        replyFromCar("Current")
        assertEquals("current-action", slackReplies().single().getStringExtra("conversation"))
    }

    @Test fun slackCanReplaceASharedSummaryActionWithANewSafeChannelAction() {
        val shared = SyntheticSlack.replyIntent(app, "shared-action")
        val child = SyntheticSlack.dm(app, "child", text = "First", title = "Paper room", isGroup = true, reply = shared)
        val grouped = Notification.Builder.recoverBuilder(app, child.notification).setGroup("paper").build()
        post(SyntheticSlack.statusBar(grouped, "child"))
        val old = replyAction()
        val summary = Notification.Builder.recoverBuilder(app, grouped).setGroupSummary(true).build()
        post(SyntheticSlack.statusBar(summary, "summary"))
        // A summary of the same message may carry the child's own action (0.3.8 report, #73).
        assertTrue(carCopy().actions.orEmpty().any { it.remoteInputs?.isNotEmpty() == true })

        val next = SyntheticSlack.dm(app, "child", text = "Second", title = "Paper room", isGroup = true,
            reply = SyntheticSlack.replyIntent(app, "latest-channel-action"))
        val nextGrouped = Notification.Builder.recoverBuilder(app, next.notification).setGroup("paper").build()
        post(SyntheticSlack.statusBar(nextGrouped, "child"))
        fire(old, "Earlier interaction")
        assertTrue(slackReplies().isEmpty())
        assertReplyStatus(R.string.car_reply_status_expired)
        replyFromCar("Reply to the latest message")
        assertEquals("latest-channel-action", slackReplies().single().getStringExtra("conversation"))
    }

    @Test fun aCancelledSlackActionShowsFailureWithoutEchoingTheDictatedText() {
        val action = SyntheticSlack.replyIntent(app, "cancelled-action")
        post(SyntheticSlack.dm(app, reply = action))
        action.cancel()
        replyFromCar("Private dictated text")
        assertTrue(slackReplies().isEmpty())
        assertFalse(TestReport.build(app).contains("Private dictated text"))
        val status = manager.allNotifications.single(::isReplyStatus)
        val statusReply = NotificationCompat.getInvisibleActions(status)
            .single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY }
        fire(statusReply, "Private dictated text")
        assertTrue(slackReplies().isEmpty())
        assertReplyStatus(R.string.car_reply_status_cancelled)
    }

    @Test fun twoConversationsSharingOneSlackActionAreBothReadOnly() {
        val before = reasonCount("SHARED_REPLY_ACTION")
        val shared = SyntheticSlack.replyIntent(app, "shared")
        post(SyntheticSlack.dm(app, key = "dm-riley", reply = shared))
        val held = replyAction()
        assertEquals(1, manager.size())
        post(SyntheticSlack.dm(app, key = "dm-sam", sender = "Sam Example", reply = shared))
        assertEquals(2, manager.size())
        assertTrue(manager.allNotifications.all { it.actions.orEmpty().none { action -> action.remoteInputs?.isNotEmpty() == true } })
        assertTrue(manager.allNotifications.all {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)!!
            style.messages.single().text.toString().contains(app.getString(R.string.car_reply_shared_action))
        })
        assertEquals(before + 2, reasonCount("SHARED_REPLY_ACTION"))
        fire(held, "Cannot route this")
        assertTrue(slackReplies().isEmpty())
    }

    @Test fun aReplyActionNotCreatedBySlackIsRefused() {
        post(SyntheticSlack.dm(app, reply = SyntheticSlack.replyIntent(app, "x", creator = "com.example.other")))
        assertEquals(1, manager.size())
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
    }

    @Test fun concurrentTypesAndTwoThreadsDispatchOnlyToTheirOriginalDestinationOnce() {
        val destinations = SyntheticSlack.Kind.entries.filter { it != SyntheticSlack.Kind.UNKNOWN }.map { it to it.name } +
            (SyntheticSlack.Kind.THREAD to "second-thread")
        val held = destinations.map { (kind, key) ->
            post(SyntheticSlack.message(app, kind, key))
            val id = BridgeState.registry.findBinding { it.notificationKey == key }!!.carNotificationId
            val copy = manager.getNotification(id)
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(copy)!!
            assertEquals(kind.group, style.isGroupConversation)
            key to copy.actions.single { it.remoteInputs?.isNotEmpty() == true }
        }
        held.reversed().forEach { (key, action) ->
            fire(action, "Reply for $key")
            fire(action, "Duplicate for $key")
        }
        assertEquals(destinations.size, slackReplies().size)
        slackReplies().forEach { sent ->
            val key = sent.getStringExtra("conversation")!!
            assertEquals("Reply for $key", RemoteInput.getResultsFromIntent(sent)!!.getCharSequence(SyntheticSlack.REPLY_KEY).toString())
        }
    }

    @Test fun unknownAndMissingRepliesStillReadAndTrackTheirLifecycle() {
        val sbn = SyntheticSlack.message(app, SyntheticSlack.Kind.UNKNOWN)
        post(sbn)
        val first = carCopy()
        post(sbn)
        assertEquals(1, manager.size())
        assertTrue(first === carCopy())
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        listener.onNotificationRemoved(sbn)
        assertEquals(0, manager.size())
        post(SyntheticSlack.dm(app, reply = null))
        assertEquals(1, manager.size())
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        BridgeState.setEnabled(app, false)
        assertEquals(0, manager.size())
    }

    @Test fun aChannelMessageWithoutAShortcutStaysReadOnly() {
        val before = reasonCount("NO_REPLY_ACTION")
        // ID-shaped values in structured fields are not evidence of what they mean.
        val sbn = SyntheticSlack.dm(app, key = "no-action", title = "#paper-kites", isGroup = true, reply = null)
        sbn.notification.extras.putString("test.route", "T0PAPER001:C0KITES001:1700000000.000100")
        post(sbn)
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        assertEquals(before + 1, reasonCount("NO_REPLY_ACTION"))
        assertTrue(BridgeState.diagnostics().contains("Reply offered through the Slack API:"))
    }

    @Test fun apiReplyIsOfferedOnlyAfterConfirmationAndDuplicatesKeepTheConsumedToken() {
        val queued = mutableListOf<Runnable>()
        listener.apiWorker = Executor { queued += it }
        listener.resolveApi = { ApiRoute.Certain(ApiDestination("T0PAPER001", "D0PAPER001")) }
        val sbn = SyntheticSlack.dm(app, reply = null, shortcutId = "D0PAPER001")
        val before = BridgeState.apiRouted
        post(sbn)
        assertEquals(1, manager.size())
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        val pendingStyle = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(carCopy())!!
        assertEquals("Lunch at noon?", pendingStyle.messages.single().text.toString())
        queued.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(replyAction())
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(carCopy())!!
        assertTrue(style.messages.single().text.toString().contains(app.getString(R.string.car_reply_main_dm)))
        assertTrue(TestReport.build(app).contains("Reply offered through the Slack API: ${before + 1}"))
        val binding = BridgeState.registry.findBinding { it.notificationKey == sbn.key }!!
        assertTrue(BridgeState.registry.consume(binding.token, "Invented response") is ConsumeResult.Dispatch)
        post(sbn)
        assertTrue(queued.isEmpty())
        assertEquals(binding, BridgeState.registry.findBinding { it.notificationKey == sbn.key })
        assertTrue(BridgeState.registry.consume(binding.token, "Invented response") is ConsumeResult.Rejected)
    }

    @Test fun anUnconfirmedApiReplyShowsFeedbackWithoutEchoingOrRetrying() {
        val destination = ApiDestination("T0PAPER001", "D0PAPER001")
        val text = "Invented dictated reply"
        listener.apiWorker = Executor { it.run() }
        listener.resolveApi = { ApiRoute.Certain(destination) }

        listOf(HandoffStatus.OUTCOME_UNKNOWN, HandoffStatus.POSTED_PLACE_UNCONFIRMED).forEach { outcome ->
            var sends = 0
            val receiver = CarActionReceiver(Executor { it.run() }) { _, target, reply, stillCurrent ->
                assertEquals(destination, target)
                assertEquals(text, reply)
                assertTrue(stillCurrent())
                sends++
                ApiReplyResult(outcome)
            }
            val source = SyntheticSlack.dm(app, key = outcome.name, reply = null, shortcutId = destination.channelId)
            post(source)
            shadowOf(Looper.getMainLooper()).idle()
            val held = replyAction()

            fire(held, text, receiver)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(outcome, BridgeState.lastHandoff)
            val messages = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(carCopy())!!.messages
            assertFalse("$outcome echoed the dictated reply", messages.any { it.text.toString() == text })
            assertReplyStatus(R.string.car_reply_status_check_slack)

            fire(held, text, receiver)
            assertEquals(1, sends)
            assertTrue(slackReplies().isEmpty())
            assertReplyStatus(R.string.car_reply_status_used)
            listener.onNotificationRemoved(source)
        }
    }

    @Test fun theApiFallbackSkipsGroupsAndKnownDmThreads() {
        listener.apiWorker = Executor { it.run() }
        listener.resolveApi = { error("The original notification cannot prove API reply placement") }
        val channel = SyntheticSlack.dm(app, key = "channel", title = "Paper kites", isGroup = true,
            reply = null, shortcutId = "C0PAPER001")
        val groupDm = SyntheticSlack.dm(app, key = "group", title = "Paper group", isGroup = true,
            reply = null, shortcutId = "G0PAPER001")
        val dmThread = SyntheticSlack.dm(app, key = "dm-thread", reply = null, shortcutId = "D0PAPER001")
        dmThread.notification.extras.putLong("com.Slack.thread_ts", 1_700_000_000L)
        listOf(channel, groupDm, dmThread).forEach { source ->
            post(source)
            val copy = carCopy()
            assertTrue(copy.actions.orEmpty().isEmpty())
            assertFalse(BridgeState.registry.findBinding { it.notificationKey == source.key }!!.canReply)
            listener.onNotificationRemoved(source)
        }
    }

    @Test fun failedApiConfirmationReportsAReasonAndKeepsTheCopyReadOnly() {
        listener.apiWorker = Executor { it.run() }
        listener.resolveApi = { ApiRoute.ReadOnly(ApiReadOnlyReason.WORKSPACE_UNCONFIRMED) }
        post(SyntheticSlack.dm(app, reply = null, shortcutId = "D0PAPER001"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        assertTrue(carCopy().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(carCopy())!!
        assertTrue(style.messages.single().text.toString().contains(app.getString(R.string.car_reply_route_unknown)))
        assertTrue(TestReport.build(app).contains("WORKSPACE_UNCONFIRMED:"))
    }

    @Test fun originalReplyNeedsNoApiLookupEvenWithAShortcut() {
        listener.resolveApi = { error("original action must be first") }
        post(SyntheticSlack.dm(app, shortcutId = "D0PAPER001"))
        replyFromCar("Invented response")
        assertEquals(1, slackReplies().size)
    }

    @Test fun removalPauseAndRouteUpdatesDiscardPendingConfirmations() {
        val queued = mutableListOf<Runnable>()
        listener.apiWorker = Executor { queued += it }
        listener.resolveApi = { ApiRoute.Certain(ApiDestination("T0PAPER001", it.routeFields.shortcutId!!)) }
        val first = SyntheticSlack.dm(app, reply = null, shortcutId = "D0PAPER001")
        post(first)
        listener.onNotificationRemoved(first)
        queued.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, manager.size())
        assertNull(BridgeState.registry.findBinding { it.notificationKey == first.key })
        post(first)
        val second = SyntheticSlack.dm(app, reply = null, shortcutId = "D0OTHER001")
        post(second)
        queued.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, manager.size())
        assertNull(BridgeState.registry.findBinding { it.notificationKey == first.key }!!.apiRoute)
        queued.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("D0OTHER001", BridgeState.registry.findBinding { it.notificationKey == first.key }!!.apiRoute!!.channelId)
        post(SyntheticSlack.dm(app, text = "New invented message", reply = null, shortcutId = "D0OTHER001"))
        BridgeState.setEnabled(app, false)
        queued.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, manager.size())
    }

    @Test fun mixedChannelAndThreadActionsKeepReadoutAndInvalidateHeldReplies() {
        val beforeReasons = reasonCount("MULTIPLE_REPLY_ACTIONS")
        val channel = SyntheticSlack.replyIntent(app, "channel-paper")
        val thread = SyntheticSlack.replyIntent(app, "thread-paper")
        post(SyntheticSlack.dm(app, key = "channel", title = "Paper room", isGroup = true, reply = channel))
        val held = replyAction()
        val mixed = SyntheticSlack.dm(app, key = "mixed", title = "Paper room", isGroup = true, reply = channel, extraReply = thread)
        post(mixed)
        assertEquals(2, manager.size())
        assertTrue(manager.allNotifications.all { it.actions.orEmpty().none { action -> action.remoteInputs?.isNotEmpty() == true } })
        fire(held, "Do not send this")
        assertTrue(slackReplies().isEmpty())
        assertReplyStatus(R.string.car_reply_status_expired)
        assertEquals(beforeReasons + 1, reasonCount("MULTIPLE_REPLY_ACTIONS"))
        val before = BridgeState.forwarded
        post(mixed)
        assertEquals(before, BridgeState.forwarded)
        assertEquals(2, manager.size())
    }

    @Test fun losingSafeReplyShapeExpiresTheHeldTokenAndKeepsText() {
        val beforeReasons = reasonCount("NO_CONTEXT")
        post(SyntheticSlack.dm(app, key = "changing"))
        val held = replyAction()
        post(SyntheticSlack.dm(app, key = "changing", isGroup = true))
        assertEquals(1, manager.size())
        assertTrue(carCopy().actions.orEmpty().none { it.remoteInputs?.isNotEmpty() == true })
        fire(held, "Late reply")
        assertTrue(slackReplies().isEmpty())
        assertTrue(BridgeState.diagnostics().contains("Slack notifications read-only (reply not offered):"))
        assertEquals(beforeReasons + 1, reasonCount("NO_CONTEXT"))
    }

    @Test fun removingTheSlackNotificationRemovesTheCarCopy() {
        val sbn = SyntheticSlack.dm(app)
        post(sbn)
        listener.onNotificationRemoved(sbn)
        assertEquals(0, manager.size())
    }

    @Test fun turningTheSwitchOffRemovesCarCopies() {
        post(SyntheticSlack.dm(app))
        replyFromCar(" ")
        assertTrue(manager.allNotifications.any(::isReplyStatus))
        BridgeState.setEnabled(app, false)
        assertEquals(0, manager.size())
    }

    @Test fun markAsReadOnlyCountsLocally() {
        post(SyntheticSlack.dm(app))
        val before = BridgeState.acknowledged
        val read = NotificationCompat.getInvisibleActions(carCopy()).single()
        CarActionReceiver().onReceive(app, shadowOf(read.actionIntent).savedIntent)
        assertEquals(before + 1, BridgeState.acknowledged)
        assertTrue(slackReplies().isEmpty())
        assertNotNull(carCopy())
    }

    @Test fun noCarCopyWithoutNotificationPermission() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.setNotificationsEnabled(false)
        post(SyntheticSlack.dm(app))
        assertEquals(0, manager.size())
        assertNull(manager.allNotifications.firstOrNull())
    }
}
