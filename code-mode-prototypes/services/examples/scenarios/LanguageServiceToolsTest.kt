package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files

class LanguageServiceToolsTest {

    private val recorded = Files.readAllLines(recordings.resolve("default-original.jsonl"))

    private fun response(index: Int, turn: Int, wrongType: Boolean = false): ChatResponse {
        val body = pilotJson.readTree(recorded[index])
        val answer = if (body.has("rows")) AssistantMessage(recorded[index]) else {
            val calls = body.path("calls").mapIndexed { i, request ->
                val args = request.path("arguments") as ObjectNode
                if (wrongType) args.put("minimum", "invalid")
                AssistantMessage.ToolCall("turn-$turn-$i", "function",
                    request.path("name").stringValue(), pilotJson.writeValueAsString(args))
            }
            AssistantMessage.builder().content("").toolCalls(calls).build()
        }
        return ChatResponse(listOf(Generation(answer)))
    }

    @Test
    fun cleanAndRepairedUseTheSameSixSpringReads() {
        for (inject in listOf(false, true)) {
            FollowUpFixture(SalesCase.ORIGINAL, RhinoProvider()).use { fixture ->
                val trace = LanguageToolTrace()
                var turns = 0
                val model = ChatModel { prompt ->
                    val turn = turns++
                    if (inject && turn == 1) {
                        assertTrue(fixture.attempts.isEmpty())
                        val badCall = prompt.instructions.filterIsInstance<AssistantMessage>().single().toolCalls.single()
                        assertEquals("invalid", pilotJson.readTree(badCall.arguments()).path("minimum").stringValue())
                        val error = prompt.instructions.filterIsInstance<ToolResponseMessage>().single().responses.single()
                        assertEquals(badCall.id(), error.id())
                        assertTrue(error.responseData().contains("sql.minimum"))
                    }
                    response(if (inject && turn > 0) turn - 1 else turn, turn)
                }
                val report = languageToolRun(fixture, model, QUESTION, inject, trace)
                fixture.verify("language-tools", report)
                assertEquals(if (inject) 5 else 4, turns)
                assertEquals(if (inject) 2 else 1, trace.sqlRequests)
                assertEquals(if (inject) 1 else 0, trace.rejections)
                assertEquals(inject, trace.injected)
                assertEquals(inject, trace.feedbackSeen)
                assertEquals(inject, trace.retryAfterFeedback)
                assertEquals(if (inject) 2 else null, trace.sqlRetryTurn)
            }
        }
    }

    @Test
    fun originalPilotChargesTheRefusedCallBeforeDispatch() {
        FollowUpFixture(SalesCase.ORIGINAL, RhinoProvider()).use { fixture ->
            var turns = 0
            val model = ChatModel { prompt ->
                val turn = turns++
                if (turn == 1) {
                    val error = prompt.instructions.filterIsInstance<ToolResponseMessage>().single().responses.single()
                    assertEquals("""{"error":"read refused"}""", error.responseData())
                }
                response(0, turn, wrongType = turn == 0)
            }
            val failure = assertThrows(IllegalStateException::class.java) {
                pilotEmbabel(model, QUESTION, pilotTools(fixture))
            }
            assertEquals("Service call limit", failure.message)
            assertEquals(2, turns)
            assertTrue(fixture.attempts.isEmpty())
        }
    }
}
