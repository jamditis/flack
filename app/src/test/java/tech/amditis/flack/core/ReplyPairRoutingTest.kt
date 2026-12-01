package tech.amditis.flack.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shapes from the Dec. 1, 2026 test report (#73): mark as read (semantic 2, no input),
 * Reply in thread (semantic 0, one key) and Reply (semantic 0, one key), generated
 * replies allowed. Expected routes follow the coordinator ruling: a one-to-one DM uses
 * Reply; a channel, a group or an unknown conversation uses Reply in thread.
 * All names, text and keys are invented.
 */
class ReplyPairRoutingTest {

    private val slackUid = 10123

    private fun action(title: String?, semantic: Int, keys: List<String>) = ReplyActionFacts(
        SLACK_PACKAGE, slackUid, slackUid, keys, showsUserInterface = true, isImmutable = false,
        title = title, semanticAction = semantic, allowGeneratedReplies = true, launchesActivity = false,
    )

    private val markRead = action("Mark as read", 2, emptyList())
    private val thread = action("Reply in thread", 0, listOf("thread_text"))
    private val reply = action("Reply", 0, listOf("reply_text"))
    private val reported = listOf(markRead, thread, reply)

    private fun facts(
        isGroup: Boolean?,
        id: ConversationIdShape,
        title: String? = if (isGroup == true) "#paper-kites" else null,
        actions: List<ReplyActionFacts> = reported,
    ) = SourceFacts(
        SLACK_PACKAGE, 0, "0|com.Slack|7|null|$slackUid", false,
        Conversation(title, isGroup, listOf(Message("Riley Example", false, "Lunch at noon?", 1_000L))),
        actions, conversationId = id,
    )

    private fun eligible(facts: SourceFacts) = CapabilityCheck.evaluate(facts) as Capability.Eligible

    @Test fun aDirectMessageUsesReply() {
        val chosen = eligible(facts(isGroup = false, id = ConversationIdShape.DM))
        assertEquals(Capability.Eligible(2, "reply_text", ReplyRule.PAIR_DM_REPLY), chosen)
        assertTrue(chosen.conversationReply)
    }

    @Test fun aChannelOrPrivateGroupUsesReplyInThread() {
        listOf(ConversationIdShape.CHANNEL, ConversationIdShape.GROUP).forEach { id ->
            val chosen = eligible(facts(isGroup = true, id = id))
            assertEquals(Capability.Eligible(1, "thread_text", ReplyRule.PAIR_GROUP_THREAD), chosen)
            assertFalse(chosen.conversationReply)
        }
    }

    @Test fun anUnknownConversationUsesReplyInThread() {
        // The report's summary rows had no conversation ID. Neither field shows a DM.
        listOf(
            facts(isGroup = null, id = ConversationIdShape.MISSING, title = "Riley Example"),
            facts(isGroup = null, id = ConversationIdShape.DM),
            facts(isGroup = false, id = ConversationIdShape.MISSING),
            facts(isGroup = false, id = ConversationIdShape.CHANNEL),
            facts(isGroup = false, id = ConversationIdShape.UNKNOWN),
        ).forEach { case ->
            assertEquals(Capability.Eligible(1, "thread_text", ReplyRule.PAIR_UNKNOWN_THREAD), CapabilityCheck.evaluate(case))
        }
    }

    @Test fun aGroupFlagWithADmShapedIdUsesReplyInThread() {
        assertEquals(Capability.Eligible(1, "thread_text", ReplyRule.PAIR_GROUP_THREAD),
            CapabilityCheck.evaluate(facts(isGroup = true, id = ConversationIdShape.DM)))
    }

    @Test fun aThreadMarkerInADirectMessageUsesReplyInThread() {
        val marked = facts(isGroup = false, id = ConversationIdShape.DM).copy(hasThreadMarker = true)
        assertEquals(Capability.Eligible(1, "thread_text", ReplyRule.PAIR_MARKER_THREAD), CapabilityCheck.evaluate(marked))
    }

    @Test fun theRouteDoesNotDependOnActionOrder() {
        listOf(
            listOf(markRead, reply, thread),
            listOf(thread, reply),
            listOf(reply, markRead, thread),
        ).forEach { order ->
            assertEquals(Capability.Eligible(order.indexOf(reply), "reply_text", ReplyRule.PAIR_DM_REPLY),
                CapabilityCheck.evaluate(facts(isGroup = false, id = ConversationIdShape.DM, actions = order)))
            assertEquals(Capability.Eligible(order.indexOf(thread), "thread_text", ReplyRule.PAIR_GROUP_THREAD),
                CapabilityCheck.evaluate(facts(isGroup = true, id = ConversationIdShape.CHANNEL, actions = order)))
        }
    }

    @Test fun titlesOtherThanSlacksEnglishOnesLeaveTheReplyOff() {
        val localized = listOf(markRead, thread.copy(title = "Responder en el hilo"), reply.copy(title = "Responder"))
        listOf(false to ConversationIdShape.DM, true to ConversationIdShape.CHANNEL).forEach { (group, id) ->
            assertEquals(Capability.ReadOnly(RejectReason.THREAD_ROUTE_UNKNOWN),
                CapabilityCheck.evaluate(facts(isGroup = group, id = id, actions = localized)))
        }
        // Without a group flag, an unrecognized pair stays read-only as before.
        assertEquals(Capability.ReadOnly(RejectReason.UNKNOWN_CONVERSATION),
            CapabilityCheck.evaluate(facts(isGroup = null, id = ConversationIdShape.MISSING, title = "Riley Example", actions = localized)))
    }

    @Test fun thePairKeepsEverySafetyCheckOnTheChosenAction() {
        listOf(
            thread.copy(creatorUid = 999) to RejectReason.CREATOR_MISMATCH,
            thread.copy(creatorPackage = "com.example.other") to RejectReason.CREATOR_MISMATCH,
            thread.copy(isImmutable = true) to RejectReason.REPLY_ACTION_IMMUTABLE,
            thread.copy(launchesActivity = true) to RejectReason.REPLY_OPENS_APP,
            thread.copy(freeFormResultKeys = listOf("a", "b")) to RejectReason.MULTIPLE_RESULT_KEYS,
        ).forEach { (unsafe, reason) ->
            assertEquals(Capability.ReadOnly(reason),
                CapabilityCheck.evaluate(facts(isGroup = true, id = ConversationIdShape.CHANNEL, actions = listOf(markRead, unsafe, reply))))
        }
    }

    @Test fun aSecondPlainReplyOrAThirdInputLeavesTheReplyOff() {
        listOf(listOf(thread, reply, reply), listOf(thread, reply, action("Smart reply", 0, listOf("text")))).forEach { actions ->
            assertEquals(Capability.ReadOnly(RejectReason.THREAD_ROUTE_UNKNOWN),
                CapabilityCheck.evaluate(facts(isGroup = true, id = ConversationIdShape.CHANNEL, actions = actions)))
        }
    }

    @Test fun aChannelWithoutATitleStaysReadOnly() {
        assertEquals(Capability.ReadOnly(RejectReason.NO_CONTEXT),
            CapabilityCheck.evaluate(facts(isGroup = true, id = ConversationIdShape.CHANNEL, title = null)))
    }
}
