package dev.agentpush.poc

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.agentpush.poc.ui.screens.UserReplyBubble
import dev.agentpush.poc.ui.theme.AgentInboxTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = AgentInboxApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionQueuedRepliesSheetTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun userReplyBubbleShowsStrictlySucceededOrFailedStatesWithoutWithdraw() {
        val queued = AgentReply(
            id = 42,
            eventId = 7,
            sessionId = "session-demo",
            text = "第一条已接受消息",
            ts = Instant.now().toString(),
            status = ReplyStatus.QUEUED,
        )
        val held = AgentReply(
            id = 43,
            eventId = 7,
            sessionId = "session-demo",
            text = "第二条钩子消息",
            ts = Instant.now().toString(),
            status = ReplyStatus.HELD,
        )
        val inFlight = AgentReply(
            id = -1,
            eventId = 7,
            sessionId = "session-demo",
            text = "正在提交的消息",
            ts = Instant.now().toString(),
            status = ReplyStatus.QUEUED,
            isLocal = true,
        )
        val failed = AgentReply(
            id = -2,
            eventId = 7,
            sessionId = "session-demo",
            text = "失败的消息",
            ts = Instant.now().toString(),
            status = ReplyStatus.FAILED,
            message = "云端请求超时",
            isLocal = true,
        )
        var retriedCount = 0

        compose.setContent {
            AgentInboxTheme {
                Column {
                    UserReplyBubble(reply = queued, onRetry = {}, onLongClick = {})
                    UserReplyBubble(reply = held, onRetry = {}, onLongClick = {})
                    UserReplyBubble(reply = inFlight, onRetry = {}, onLongClick = {})
                    UserReplyBubble(
                        reply = failed,
                        onRetry = { retriedCount += 1 },
                        onLongClick = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onAllNodesWithText("已发送").assertCountEquals(2)
        compose.onAllNodesWithText("排队中").assertCountEquals(0)
        compose.onAllNodesWithText("已交给钩子").assertCountEquals(0)
        compose.onAllNodesWithText("撤回").assertCountEquals(0)

        compose.onNodeWithText("发送失败，点此重试 · 云端请求超时").performClick()
        compose.runOnIdle { assertEquals(1, retriedCount) }
    }
}
