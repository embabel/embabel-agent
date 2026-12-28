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

import com.embabel.common.util.EmbabelObjectMapperHolder
import com.fasterxml.jackson.databind.JsonNode
import io.a2a.spec.SendStreamingMessageResponse
import io.a2a.spec.StreamingEventKind
import io.a2a.util.Utils
import tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS
import tools.jackson.databind.node.ObjectNode
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy
import javax.annotation.concurrent.Immutable
import javax.annotation.concurrent.ThreadSafe
import kotlin.concurrent.withLock

/**
 * Handles streaming functionality for A2A messages.
 * Task events are recorded whether or not a client is connected, and delivered to every stream subscribed to the task.
 */
@Service
@ThreadSafe
class A2AStreamingHandler(
    private val embabelObjectMapperHolder: EmbabelObjectMapperHolder,
    private val taskStateManager: TaskStateManager
) {
    private val logger = LoggerFactory.getLogger(A2AStreamingHandler::class.java)
    private val activeStreams = ConcurrentHashMap<String, ActiveStream>()
    private val taskSubscribers = ConcurrentHashMap<String, TaskSubscribers>()

    /**
     * An open stream, with the JSON-RPC id of the request it answers
     */
    @Immutable
    private data class ActiveStream(
        val emitter: SseEmitter,
        val requestId: Any?,
    )

    /**
     * Publishing an event and replaying the task to a new subscriber both hold [lock],
     * so a subscriber receives every event once, in order, and the final event before its stream closes.
     */
    @ThreadSafe
    private class TaskSubscribers {
        val lock = ReentrantLock()
        @GuardedBy("lock")
        val streamIds = mutableSetOf<String>()
    }

    /**
     * Creates a new SSE stream for the given stream ID, not attached to a task
     * @param streamId Server-side key of the stream. Must be unique, so it must not be the client's request id
     * @param requestId JSON-RPC id of the request, sent back unchanged in every event
     */
    fun createStream(streamId: String, requestId: Any?): SseEmitter {
        logger.info("Creating SSE stream for streamId: {}", streamId)
        return openEmitter(streamId, requestId)
    }

    /**
     * Opens a stream that runs the task, or returns null when the task is already running.
     *
     * A running task cannot take another message: the agent is already working on the message that
     * started it, and A2A has no way to hand it a second one. The caller answers such a request
     * with an error; a client that only wants to follow the running task uses tasks/resubscribe.
     *
     * The check and the registration happen together under the task's lock, so no other thread can
     * start the task, publish to it or finish it in between. Two streams opened for the same task at
     * the same moment therefore cannot both run it: the first one takes the lock and registers the
     * task as running, and the second one sees that and gets null.
     *
     * @param streamId Server-side key of the stream. Must be unique, so it must not be the client's request id
     * @param requestId JSON-RPC id of the request, sent back unchanged in every event
     * @return the new stream, which the caller must run the task on, or null if the task is already running
     */
    fun openTaskStream(
        streamId: String,
        taskId: String,
        contextId: String,
        requestId: Any?,
    ): SseEmitter? {
        logger.info("Opening SSE stream for streamId: {}, taskId: {}", streamId, taskId)
        return claimTask(taskId) { subscribers ->
            // Register the stream and the task before the lock is released,
            // so that anything opening the task after this point sees it running
            val emitter = openEmitter(streamId, requestId)
            taskStateManager.registerTask(taskId, contextId, streamId)
            subscribers.streamIds.add(streamId)
            emitter
        }
    }

    /**
     * Starts the task without a stream, for message/send, or returns false when the task is already running.
     *
     * Decided under the task's lock, as in [openTaskStream]. Whichever request for the task takes the lock
     * first runs it, whether it is a message/send or a message/stream; every later request for the task
     * gets false or null until the task finishes.
     */
    fun startTask(taskId: String, contextId: String): Boolean =
        claimTask(taskId) {
            // Registered before the lock is released, so that anything opening the task after this point sees it running
            taskStateManager.registerTask(taskId, contextId)
        } != null

    /**
     * Registers the task as running by calling [start] under the task's lock, and returns its result,
     * or returns null without calling it when the task is already running.
     * [openTaskStream] and [startTask] both go through here, so a task is checked and registered in one step.
     */
    private fun <T : Any> claimTask(taskId: String, start: (TaskSubscribers) -> T): T? {
        while (true) {
            // The task's TaskSubscribers: the ids of the streams that receive the task's events, and the lock
            // that every publish, replay and registration for the task takes, so they run one at a time.
            // subscribersOf returns the task's entry in taskSubscribers, creating it if the task has none.
            val subscribers = subscribersOf(taskId)
            subscribers.lock.withLock {
                // Between subscribersOf() above and taking the lock, another thread may have published the
                // task's final event. publishTaskEvent then closes the task's streams and deletes the task's
                // entry from taskSubscribers, so the TaskSubscribers we hold is no longer the task's entry.
                // Its lock would no longer keep out a request that holds the lock of the task's current entry,
                // and a stream added to it would never receive an event, because later publishes look up the
                // task's entry in taskSubscribers, and that is now a different TaskSubscribers.
                // So go on only if the TaskSubscribers we hold is still the task's entry in taskSubscribers.
                // If it is not, release the lock and go round the loop again: subscribersOf then returns
                // the task's current entry.
                if (taskSubscribers[taskId] === subscribers) {
                    // Already running: refuse. Nothing is registered, and the running task is left as it is.
                    if (taskStateManager.isTaskActive(taskId)) return null
                    // Not running: this request runs the task
                    return start(subscribers)
                }
            }
        }
    }

    private fun openEmitter(streamId: String, requestId: Any?): SseEmitter {
        val emitter = SseEmitter(Long.MAX_VALUE)
        activeStreams[streamId] = ActiveStream(emitter, requestId)
        emitter.onCompletion {
            logger.info("Stream completed for streamId: {}", streamId)
            activeStreams.remove(streamId)
        }
        emitter.onTimeout {
            logger.info("Stream timed out for streamId: {}", streamId)
            activeStreams.remove(streamId)
        }
        return emitter
    }

    /**
     * Resubscribes to an existing task by creating a new stream and replaying events
     */
    fun resubscribeToTask(taskId: String, newStreamId: String, requestId: Any?): SseEmitter {
        logger.info("Resubscribing to task: taskId={}, newStreamId={}", taskId, newStreamId)

        // Check if task exists
        if (!taskStateManager.taskExists(taskId)) {
            throw IllegalArgumentException("Task not found: $taskId")
        }

        // Attach the new stream without registering the task again, which would reset its state
        val emitter = createStream(newStreamId, requestId)
        taskStateManager.updateStreamId(taskId, newStreamId)

        // Replay without recording again; the emitter buffers events until the response is ready.
        while (true) {
            // The task's TaskSubscribers: the ids of the streams that receive the task's events, and the lock
            // that every publish, replay and registration for the task takes, so they run one at a time.
            // subscribersOf returns the task's entry in taskSubscribers, creating it if the task has none.
            val subscribers = subscribersOf(taskId)
            val attached = subscribers.lock.withLock {
                // Between subscribersOf() above and taking the lock, another thread may have published the
                // task's final event. publishTaskEvent then closes the task's streams and deletes the task's
                // entry from taskSubscribers, so the TaskSubscribers we hold is no longer the task's entry.
                // Replaying under its lock would not keep out a publish that holds the lock of the task's
                // current entry, and a stream added to it would never receive an event.
                // So go on only if the TaskSubscribers we hold is still the task's entry in taskSubscribers.
                // If it is not, release the lock and go round the loop again: subscribersOf then returns
                // the task's current entry.
                if (taskSubscribers[taskId] !== subscribers) {
                    false
                } else {
                    taskStateManager.getTaskEvents(taskId).forEach { event ->
                        sendStreamEvent(newStreamId, event)
                    }
                    if (taskStateManager.isTaskActive(taskId)) {
                        subscribers.streamIds.add(newStreamId)
                    } else {
                        closeStream(newStreamId)
                        taskSubscribers.remove(taskId, subscribers)
                    }
                    true
                }
            }
            if (attached) return emitter
        }
    }

    /**
     * Records an event for the task and sends it to the streams subscribed to the task.
     * The streams are closed once the task is finished.
     */
    fun publishTaskEvent(taskId: String, event: StreamingEventKind) {
        while (true) {
            // The task's TaskSubscribers: the ids of the streams that receive the task's events, and the lock
            // that every publish, replay and registration for the task takes, so they run one at a time.
            // subscribersOf returns the task's entry in taskSubscribers, creating it if the task has none.
            val subscribers = subscribersOf(taskId)
            val published = subscribers.lock.withLock {
                // Between subscribersOf() above and taking the lock, another thread may have published the
                // task's final event. That publish closed the task's streams and deleted the task's entry from
                // taskSubscribers, so the TaskSubscribers we hold is no longer the task's entry, and its streams
                // are no longer the ones subscribed to the task.
                // So go on only if the TaskSubscribers we hold is still the task's entry in taskSubscribers.
                // If it is not, release the lock and go round the loop again: subscribersOf then returns
                // the task's current entry.
                if (taskSubscribers[taskId] !== subscribers) {
                    false
                } else {
                    taskStateManager.recordEvent(taskId, event)
                    subscribers.streamIds.retainAll(activeStreams.keys)
                    subscribers.streamIds.forEach { streamId ->
                        sendStreamEvent(streamId, event)
                    }
                    if (!taskStateManager.isTaskActive(taskId)) {
                        // closeStream ends each client's SSE response. clear() then forgets the closed streams, so a
                        // thread that still holds these subscribers after they are removed below finds no stream to send to
                        subscribers.streamIds.forEach(::closeStream)
                        subscribers.streamIds.clear()
                        taskSubscribers.remove(taskId, subscribers)
                    }
                    true
                }
            }
            if (published) return
        }
    }

    private fun subscribersOf(taskId: String): TaskSubscribers =
        taskSubscribers.computeIfAbsent(taskId) { TaskSubscribers() }

    /**
     * Sends a streaming event to the specified stream without recording it
     */
    fun sendStreamEvent(streamId: String, event: StreamingEventKind) {
        val stream = activeStreams[streamId] ?: run {
            logger.warn("No active stream found for streamId: {}", streamId)
            return
        }
        val emitter = stream.emitter

        try {
            // All events must be wrapped in SendStreamingMessageResponse per A2A protocol.
            // A number the SDK stored as a string is put back after serialization.
            val eventData = SseEmitter.event()
                .data(eventJson(stream.requestId, event), MediaType.APPLICATION_JSON)
            emitter.send(eventData)
        } catch (e: Exception) {
            logger.error("Error sending stream event", e)
            emitter.completeWithError(e)
        }
    }

    private fun eventJson(requestId: Any?, event: StreamingEventKind): String {
        val mapper = embabelObjectMapperHolder.get()
        val response = SendStreamingMessageResponse("2.0", idAcceptedBySdk(requestId), event, null)
        val json = mapper.writeValueAsString(response)
        val original = requestId as? JsonNode ?: return json
        val tree = mapper.readTree(json) as? ObjectNode ?: return json
        val originalId = mapper.reader().with(USE_BIG_DECIMAL_FOR_FLOATS)
            .readTree(Utils.OBJECT_MAPPER.writeValueAsString(original))
        tree.set("id", originalId)
        return mapper.writeValueAsString(tree)
    }

    /**
     * Closes the specified stream
     */
    fun closeStream(streamId: String) {
        activeStreams.remove(streamId)?.emitter?.complete()
    }
}
