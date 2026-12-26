/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.a2a.server.support

import com.embabel.agent.a2a.A2AContextIdThreadLocalAccessor
import com.embabel.agent.a2a.A2A_CONTEXT_ID_SPAN_KEY
import com.embabel.agent.a2a.A2A_MESSAGE_SEND
import com.embabel.agent.a2a.A2A_MESSAGE_STREAM
import com.embabel.agent.a2a.A2A_METHOD_KEY
import com.embabel.agent.a2a.A2A_METHOD_SEND_VALUE
import com.embabel.agent.a2a.A2A_METHOD_STREAM_VALUE
import com.embabel.agent.a2a.A2A_TASK_ID_KEY
import com.embabel.agent.a2a.server.A2ARequestEvent
import com.embabel.agent.a2a.server.A2ARequestHandler
import com.embabel.agent.a2a.server.A2AResponseEvent
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.api.common.autonomy.AgentProcessExecution
import com.embabel.agent.api.common.autonomy.Autonomy
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.library.HasContent
import com.embabel.common.util.EmbabelObjectMapperHolder
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.a2a.spec.*
import io.a2a.spec.InternalError
import io.a2a.util.Utils
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.OffsetDateTime
import java.util.*
import javax.annotation.concurrent.ThreadSafe

/**
 * Handle A2A messages according to the A2A protocol.
 * Doesn't dictate mapping to URLs: a router or controller
 * in front of this class must handle that.
 */
@Service
@ThreadSafe
class AutonomyA2ARequestHandler(
    private val autonomy: Autonomy,
    private val agenticEventListener: AgenticEventListener,
    private val streamingHandler: A2AStreamingHandler,
    private val taskStateManager: TaskStateManager,
    private val observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
    private val objectMapperHolder: EmbabelObjectMapperHolder = EmbabelObjectMapperHolder.createDefault(),
) : A2ARequestHandler {

    private val logger = LoggerFactory.getLogger(A2ARequestHandler::class.java)

    override fun handleJsonRpcStream(request: StreamingJSONRPCRequest<*>): SseEmitter =
        handleJsonRpcStream(request, request.id)

    override fun handleJsonRpcStream(request: StreamingJSONRPCRequest<*>, requestId: Any?): SseEmitter =
        handleJsonRpcStream(request, requestId, emptyList())

    override fun handleJsonRpcStream(
        request: StreamingJSONRPCRequest<*>,
        requestId: Any?,
        sessions: List<A2AServerExtension.Session>,
    ): SseEmitter {
        // StreamingJSONRPCRequest is sealed: these are the only streaming requests
        return when (request) {
            // message/stream: runs an agent and streams the task's events as they happen
            is SendStreamingMessageRequest -> handleMessageStream(request, requestId, sessions)
            // tasks/resubscribe: replays an existing task's events, then streams the ones still to come.
            // It runs no agent, so the card handler activates no extension for it
            is TaskResubscriptionRequest -> handleTaskResubscribe(request, requestId)
        }
    }

    override fun handleJsonRpc(
        request: NonStreamingJSONRPCRequest<*>,
    ): JSONRPCResponse<*> = handleJsonRpc(request, emptyList())

    override fun handleJsonRpc(
        request: NonStreamingJSONRPCRequest<*>,
        sessions: List<A2AServerExtension.Session>,
    ): JSONRPCResponse<*> {
        logger.info("Received JSONRPC message {}: {}", request.method, request::class.java.name)
        agenticEventListener.onPlatformEvent(
            A2ARequestEvent(
                agentPlatform = autonomy.agentPlatform,
                request = request,
            )
        )
        // Sessions are closed on every path, including the early returns in handleMessageSend
        val result = try {
            when (request) {
                is SendMessageRequest -> {
                    val messageSendParams = request.params
                    handleMessageSend(request, messageSendParams, sessions)
                }

                is GetTaskRequest -> {
                    val tqp = request.params
                    handleTasksGet(request, tqp)
                }

                is CancelTaskRequest -> {
                    val tip = request.params
                    handleCancelTask(request, tip)
                }

                else -> {
                    logger.warn("Unsupported method: {}", request.method)
                    throw UnsupportedOperationException("Method ${request.method} is not supported")
                }
            }
        } finally {
            closeAll(sessions)
        }
        agenticEventListener.onPlatformEvent(
            A2AResponseEvent(
                agentPlatform = autonomy.agentPlatform,
                response = result,
            )
        )
        return result
    }

    private fun handleMessageSend(
        request: SendMessageRequest,
        params: MessageSendParams,
        sessions: List<A2AServerExtension.Session>,
    ): JSONRPCResponse<*> {
        val intent = intentOf(params.message)
        logger.info("Handling message send request with intent: '{}'", intent)
        val taskId = ensureTaskId(params.message.taskId)
        val contextId = ensureContextId(params.message.contextId)
        // A running task cannot take another message; see handleMessageStream
        if (!streamingHandler.startTask(taskId, contextId)) {
            return JSONRPCErrorResponse(request.id, alreadyRunning(taskId))
        }

        // Two separate correlation mechanisms flow through every A2A call:
        //   traceparent (W3C)  — OTel injects this into every outbound HTTP call automatically,
        //                        including calls to LLM providers, via the instrumented RestClient.
        //   contextId          — application-level session identifier; carried inside the A2A
        //                        message body only.  NOT placed in OTel baggage because the
        //                        instrumented RestClient injects baggage as HTTP headers on every
        //                        outbound call — including to OpenAI, Anthropic, and other LLM
        //                        providers — sending an internal session ID to third parties.
        //                        Recorded here as a span tag so it is queryable in traces without
        //                        being forwarded further.
        // a2a.method is bounded ("message/send" | "message/stream") — low cardinality, safe as
        // a metric label and exported to both metrics and traces.
        // taskId and contextId are per-request UUIDs (unbounded) — high-cardinality keys are
        // exported to traces/spans only, never to metrics, avoiding cardinality explosion.
        //
        // From here on the task is registered as running (startTask). If the launch fails before the agent
        // runs, the task must still be failed: otherwise it stays working, and every later message to it is
        // refused as already running.
        val observation = try {
            Observation.createNotStarted(A2A_MESSAGE_SEND, observationRegistry)
                .lowCardinalityKeyValue(A2A_METHOD_KEY, A2A_METHOD_SEND_VALUE)
                .highCardinalityKeyValue(A2A_TASK_ID_KEY, taskId)
                .highCardinalityKeyValue(A2A_CONTEXT_ID_SPAN_KEY, contextId)
                .start()
        } catch (e: Throwable) {
            logger.error("Could not start message send task {}", taskId, e)
            // The observation is not stopped: its start failed, and its handlers may not expect a stop
            return failMessageSend(request, params, taskId, contextId, e)
        }
        // Lets EmbabelA2AClient forward contextId on the agent's outbound calls. Not kept in the OTel
        // Context: the tracing bridge rebuilds that on every child observation scope and drops custom keys.
        // Pushed before the try, so the finally always has a value to pop; it only sets a ThreadLocal.
        A2AContextIdThreadLocalAccessor.push(contextId)
        // Opened inside the try, so a failure to open it still fails the task. Null if it never opened.
        var observationScope: Observation.Scope? = null
        try {
            observationScope = observation.openScope()
            val result = autonomy.chooseAndRunAgent(
                intent = intent,
                processOptions = sessions.fold(ProcessOptions()) { options, session -> session.processOptions(options) },
            )

            // Extract content for status message if output is HasContent
            val statusMessage = extractContentForDisplay(result)

            val task = resultTask(taskId, contextId, params, result, statusMessage)
            // Extension data reaches only the response to the request that asked for it. The task is
            // stored without it, so tasks/get and tasks/resubscribe, which did not ask, never see it.
            streamingHandler.publishTaskEvent(taskId, task)

            val jSONRPCResponse = request.successResponseWith(result = decorated(task, sessions))
            logger.info("Handled message send request, response={}", jSONRPCResponse)
            return jSONRPCResponse
        } catch (e: Throwable) {
            // Throwable, not Exception: an Error must still fail the task, or it stays working and its streams stay open
            logger.error("Error handling message send request", e)
            observation.error(e)
            return failMessageSend(request, params, taskId, contextId, e)
        } finally {
            // Undone in reverse order of setup: the scope was opened after the push
            observationScope?.close()
            A2AContextIdThreadLocalAccessor.pop()
            observation.stop()
        }
    }

    /** The finished task, without extension data. */
    private fun resultTask(
        taskId: String,
        contextId: String,
        params: MessageSendParams,
        result: AgentProcessExecution,
        statusMessage: String,
    ): Task = Task.Builder()
        .id(taskId)
        .contextId(contextId)
        .status(createCompletedTaskStatus(params, statusMessage))
        .history(listOfNotNull(params.message))
        .artifacts(listOf(createResultArtifact(result, params.configuration?.acceptedOutputModes)))
        .build()

    /** The task as each session decorated it, in registration order. */
    private fun decorated(task: Task, sessions: List<A2AServerExtension.Session>): Task =
        sessions.fold(task) { built, session -> session.decorate(built) }

    /** Closes in reverse order of activation, like the rest of the request's cleanup. */
    private fun closeAll(sessions: List<A2AServerExtension.Session>) {
        sessions.asReversed().forEach { session ->
            try {
                session.close()
            } catch (e: Throwable) {
                logger.warn("Extension session failed to close", e)
            }
        }
    }

    /**
     * Fails a message send task: publishes the failed task, which ends it and closes any stream resubscribed
     * to it, and returns the internal error that answers the request.
     */
    private fun failMessageSend(
        request: SendMessageRequest,
        params: MessageSendParams,
        taskId: String,
        contextId: String,
        e: Throwable,
    ): JSONRPCResponse<*> {
        streamingHandler.publishTaskEvent(
            taskId,
            Task.Builder()
                .id(taskId)
                .contextId(contextId)
                .status(createFailedTaskStatus(params, e))
                .history(listOfNotNull(params.message))
                .build()
        )
        return JSONRPCErrorResponse(request.id, InternalError("Internal error: ${e.message}"))
    }

    fun handleMessageStream(request: SendStreamingMessageRequest, requestId: Any? = request.id): SseEmitter =
        handleMessageStream(request, requestId, emptyList())

    private fun handleMessageStream(
        request: SendStreamingMessageRequest,
        requestId: Any?,
        sessions: List<A2AServerExtension.Session>,
    ): SseEmitter {
        val params = request.params
        // Streams are keyed by a server id: clients may reuse a request id across concurrent streams
        val streamId = UUID.randomUUID().toString()
        val taskId = ensureTaskId(params.message.taskId)
        val contextId = ensureContextId(params.message.contextId)

        // Null when the task is already running. Its agent is working on the message that started it and
        // cannot take this one, so the client gets an error rather than a stream that never sees its message.
        // Running a second agent instead would publish into the same task, and the first completion would
        // close both responses. A client that only wants to follow the running task uses tasks/resubscribe.
        val emitter = streamingHandler.openTaskStream(streamId, taskId, contextId, requestId)
            ?: return errorStream(requestId, alreadyRunning(taskId)).also { closeAll(sessions) }

        // From here on the task is registered as running (openTaskStream). If the launch fails before the
        // agent's thread takes over, the task must still be failed: otherwise it stays working, its stream
        // stays open, and every later message to it is refused as already running.
        val observation = try {
            Observation.createNotStarted(A2A_MESSAGE_STREAM, observationRegistry)
                .lowCardinalityKeyValue(A2A_METHOD_KEY, A2A_METHOD_STREAM_VALUE)
                .highCardinalityKeyValue(A2A_TASK_ID_KEY, taskId)
                .highCardinalityKeyValue(A2A_CONTEXT_ID_SPAN_KEY, contextId)
                .start()
        } catch (e: Throwable) {
            logger.error("Could not start streaming task {}", taskId, e)
            // The final FAILED event ends the task and closes its streams, this one included.
            // Closing this stream again covers a failure to publish; closing a closed stream does nothing.
            // The observation is not stopped: its start failed, and its handlers may not expect a stop.
            publishStreamFailure(taskId, contextId, params, e)
            streamingHandler.closeStream(streamId)
            closeAll(sessions)
            return emitter
        }

        Thread.startVirtualThread {
            // Same as handleMessageSend: lets EmbabelA2AClient forward contextId on outbound calls.
            // Pushed before the try, so the finally always has a value to pop; it only sets a ThreadLocal.
            A2AContextIdThreadLocalAccessor.push(contextId)
            // Opened inside the try, so a failure to open it still fails the task. Null if it never opened.
            var observationScope: Observation.Scope? = null
            try {
                // openScope() makes a2a.message.stream the current observation on this thread so
                // agent execution spans register as its children in the trace hierarchy.
                observationScope = observation.openScope()
                // Send initial status event
                streamingHandler.publishTaskEvent(
                    taskId,
                    TaskStatusUpdateEvent.Builder()
                        .taskId(taskId)
                        .contextId(contextId)
                        .status(createWorkingTaskStatus(params, "Task started..."))
                        .build(),
                )

                val intent = intentOf(params.message).ifEmpty { "Task $taskId" }

                streamingHandler.publishTaskEvent(
                    taskId,
                    TaskStatusUpdateEvent.Builder()
                        .taskId(taskId)
                        .contextId(contextId)
                        .status(createWorkingTaskStatus(params, "Processing task..."))
                        .build(),
                )

                // Execute the task using autonomy service
                val result = autonomy.chooseAndRunAgent(
                    intent = intent,
                    processOptions = sessions.fold(ProcessOptions()) { options, session -> session.processOptions(options) },
                )
                logger.debug("Task execution result: {}", result)

                // Extract content for status message if output is HasContent
                val statusMessage = extractContentForDisplay(result)

                // A stream ends with a status update, not a task, so it carries no artifact. Only when an
                // extension is active, which may add to the result artifact, is the artifact sent, just
                // before the final status. Without one, the stream is unchanged. Sent to this stream only,
                // not recorded: a resubscriber did not ask for the extension, so it is not replayed.
                if (sessions.isNotEmpty()) {
                    decorated(resultTask(taskId, contextId, params, result, statusMessage), sessions).artifacts.forEach { artifact ->
                        streamingHandler.sendStreamEvent(
                            streamId,
                            TaskArtifactUpdateEvent.Builder()
                                .taskId(taskId)
                                .contextId(contextId)
                                .artifact(artifact)
                                .lastChunk(true)
                                .build(),
                        )
                    }
                }

                // Send FINAL status update with content
                // Per A2A spec: final status-update with final=true is sufficient for completion
                // Task objects in streaming should only appear at the beginning, not at the end
                streamingHandler.publishTaskEvent(
                    taskId,
                    TaskStatusUpdateEvent.Builder()
                        .taskId(taskId)
                        .contextId(contextId)
                        .status(createCompletedTaskStatus(params, statusMessage))
                        .isFinal(true)
                        .build(),
                )
            } catch (e: Throwable) {
                logger.error("Streaming error", e)
                observation.error(e)
                publishStreamFailure(taskId, contextId, params, e)
            } finally {
                // Undone in reverse order of setup: the scope was opened after the push
                observationScope?.close()
                A2AContextIdThreadLocalAccessor.pop()
                observation.stop()
                streamingHandler.closeStream(streamId)
                closeAll(sessions)
            }
        }

        return emitter
    }

    /**
     * Publishes the final FAILED status of a streaming task, which ends the task and closes its streams.
     * A failure to publish is only logged: the caller is already handling a failure.
     */
    private fun publishStreamFailure(taskId: String, contextId: String, params: MessageSendParams, e: Throwable) {
        try {
            streamingHandler.publishTaskEvent(
                taskId,
                TaskStatusUpdateEvent.Builder()
                    .taskId(taskId)
                    .contextId(contextId)
                    .status(createFailedTaskStatus(params, e))
                    .isFinal(true)
                    .build(),
            )
        } catch (sendError: Exception) {
            logger.error("Error sending error event", sendError)
        }
    }

    /**
     * Handles task resubscription requests
     */
    fun handleTaskResubscribe(request: TaskResubscriptionRequest, requestId: Any? = request.id): SseEmitter {
        val params = request.params
        val taskId = params.id  // TaskIdParams.id contains the task identifier
        val streamId = UUID.randomUUID().toString()

        logger.info("Handling task resubscribe request for taskId: {}, streamId: {}", taskId, streamId)

        return try {
            streamingHandler.resubscribeToTask(taskId, streamId, requestId)
        } catch (e: IllegalArgumentException) {
            logger.warn("Task not found for resubscribe: {}", taskId)
            errorStream(requestId, TaskNotFoundError())
        } catch (e: Exception) {
            logger.error("Error resubscribing to task: {}", taskId, e)
            val emitter = SseEmitter(Long.MAX_VALUE)
            emitter.completeWithError(e)
            emitter
        }
    }

    /**
     * The error for a message to a task that is already running: this server cannot hand a running agent
     * another message. UnsupportedOperationError, because the request is valid but this server does not support it.
     */
    private fun alreadyRunning(taskId: String) = UnsupportedOperationError(
        null,
        "Task $taskId is already running and cannot take another message; use tasks/resubscribe to follow it",
        null,
    )

    /**
     * A stream that sends [error] as its only event, answering [requestId], and then closes.
     */
    private fun errorStream(requestId: Any?, error: JSONRPCError): SseEmitter {
        val emitter = SseEmitter(Long.MAX_VALUE)
        emitter.send(
            SseEmitter.event()
                // Written with the A2A SDK's own mapper, which serializes the error as a JSON-RPC error
                // rather than as an exception with its stack trace
                .data(errorJson(requestId, error), MediaType.APPLICATION_JSON)
        )
        emitter.complete()
        return emitter
    }

    /**
     * The JSON-RPC error response for [error], with the request id exactly as the client sent it.
     */
    private fun errorJson(requestId: Any?, error: JSONRPCError): String {
        val json = Utils.toJsonString(JSONRPCErrorResponse(idAcceptedBySdk(requestId), error))
        val original = requestId as? JsonNode ?: return json
        val tree = Utils.OBJECT_MAPPER.readTree(json) as ObjectNode
        tree.set<JsonNode>("id", original)
        return Utils.OBJECT_MAPPER.writeValueAsString(tree)
    }

    private fun handleTasksGet(
        request: GetTaskRequest,
        params: TaskQueryParams,
    ): GetTaskResponse {
        val task = taskStateManager.getTask(params.id)
            ?: return GetTaskResponse(request.id, TaskNotFoundError())
        return GetTaskResponse(request.id, task)
    }

    private fun handleCancelTask(
        request: CancelTaskRequest,
        tip: TaskIdParams,
    ): CancelTaskResponse {
        // Agent processes run to completion, so no task can be canceled
        val error = if (taskStateManager.taskExists(tip.id)) TaskNotCancelableError() else TaskNotFoundError()
        return CancelTaskResponse(request.id, error)
    }

    private fun createFailedTaskStatus(
        params: MessageSendParams,
        e: Throwable,
    ): TaskStatus = TaskStatus(
        TaskState.FAILED,
        Message.Builder()
            .messageId(UUID.randomUUID().toString())
            .role(Message.Role.AGENT)
            .parts(listOf(TextPart("Error: ${e.message}")))
            .contextId(params.message.contextId)
            .taskId(params.message.taskId)
            .build(),
        OffsetDateTime.now()
    )

    private fun createCompletedTaskStatus(
        params: MessageSendParams,
        textPart: String = "Task completed successfully",
    ): TaskStatus = TaskStatus(
        TaskState.COMPLETED,
        Message.Builder()
            .messageId(UUID.randomUUID().toString())
            .role(Message.Role.AGENT)
            .parts(listOf(TextPart(textPart)))
            .contextId(params.message.contextId)
            .taskId(params.message.taskId)
            .build(),
        OffsetDateTime.now()
    )

    private fun createWorkingTaskStatus(
        params: MessageSendParams,
        textPart: String = "Working...",
    ): TaskStatus = TaskStatus(
        TaskState.WORKING,
        Message.Builder()
            .messageId(UUID.randomUUID().toString())
            .role(Message.Role.AGENT)
            .parts(listOf(TextPart(textPart)))
            .contextId(params.message.contextId)
            .taskId(params.message.taskId)
            .build(),
        OffsetDateTime.now()
    )

    /**
     * Joins every text part of the message, so no part of a multi-part message is lost
     */
    private fun intentOf(message: Message): String =
        message.parts.filterIsInstance<TextPart>().joinToString("\n") { it.text }

    private fun ensureContextId(providedContextId: String?): String {
        return providedContextId ?: ("ctx_" + UUID.randomUUID().toString())
    }

    private fun ensureTaskId(providedTaskId: String?): String {
        return providedTaskId ?: UUID.randomUUID().toString()
    }

    /**
     * Extracts content from AgentProcessExecution for display in status messages.
     * If output implements HasContent, returns the content field.
     * Otherwise, returns a generic completion message.
     */
    private fun extractContentForDisplay(result: AgentProcessExecution): String {
        val output = result.output
        return if (output is HasContent) {
            output.content
        } else {
            "Task completed successfully"
        }
    }

    private fun createResultArtifact(
        result: AgentProcessExecution,
        acceptedOutputModes: List<String>? = emptyList(),
    ): Artifact {
        val parts = buildList {
            val output = result.output

            // Convert with the platform's mapper first, so its serializers apply: the A2A SDK writes the response with its own mapper
            val jsonValue = objectMapperHolder.get().convertValue(output, Any::class.java)
            val data = if (output is HasContent) {
                add(TextPart(output.content))
                if (jsonValue is Map<*, *>) jsonValue - "content" else jsonValue
            } else {
                jsonValue
            }
            add(DataPart(mapOf("output" to data)))
        }

        return Artifact.Builder()
            .artifactId(UUID.randomUUID().toString())
            .parts(parts)
            .build()
    }
}

fun SendMessageRequest.successResponseWith(result: EventKind): SendMessageResponse {
    return SendMessageResponse(
        this.id,
        result,
    )
}
