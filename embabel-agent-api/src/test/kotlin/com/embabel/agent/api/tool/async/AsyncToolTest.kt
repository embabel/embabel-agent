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
package com.embabel.agent.api.tool.async

import com.embabel.agent.api.common.Asyncer
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ArtifactSinkingTool
import com.embabel.agent.api.tool.BlackboardSink
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.async.AsyncTool.AsyncToolResult
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.agent.core.Blackboard
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.common.ai.model.ModelSelectionContext
import com.embabel.common.ai.model.ModelSelectionContextHolder
import com.embabel.common.ai.model.ProviderCredential
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AsyncToolTest {

    private val executor = Executors.newCachedThreadPool()
    private val asyncer = ExecutorAsyncer(executor)
    private val objectMapper = jacksonObjectMapper()

    private val completions = CopyOnWriteArrayList<AsyncToolCompletion>()
    private val listener = AsyncToolListener { completions += it }

    private val release = CountDownLatch(1)
    private val runs = AtomicInteger()

    /** Blocks until [release] is counted down, then echoes its input. */
    private val slowTool = Tool.of("render_image", "Renders an image") { input ->
        runs.incrementAndGet()
        release.await(10, TimeUnit.SECONDS)
        Tool.Result.text("rendered $input")
    }

    private var ids = AtomicInteger()
    private val interruptsIgnored = AtomicInteger()

    /** Like [slowTool] but ignores interrupts, as a tool stuck in non-interruptible I/O would. */
    private val stubbornTool = Tool.of("render_image", "Renders an image") { input ->
        runs.incrementAndGet()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (release.count > 0 && System.nanoTime() < deadline) {
            try {
                release.await(50, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                interruptsIgnored.incrementAndGet()
            }
        }
        Tool.Result.text("rendered $input")
    }

    /** Defaults to per-input joining and no failure cooldown; tests of those options turn them on. */
    private fun asyncTool(
        delegate: Tool = slowTool,
        asyncer: Asyncer = this.asyncer,
        listener: AsyncToolListener = this.listener,
        timeout: Duration? = null,
        onePendingPerTool: Boolean = false,
        failureCooldown: Duration? = null,
    ) = AsyncTool(delegate, asyncer, listener, timeout, onePendingPerTool, failureCooldown) { "r${ids.incrementAndGet()}" }

    @AfterEach
    fun tearDown() {
        release.countDown()
        executor.shutdownNow()
    }

    private fun callId(result: Tool.Result): String {
        assertInstanceOf(Tool.Result.Text::class.java, result)
        val json = objectMapper.readTree((result as Tool.Result.Text).content)
        assertEquals("pending", json["status"].asString())
        return json["callId"].asString()
    }

    /** Waits for the call to finish; a fast tool may already be done. */
    private fun await(tool: AsyncTool, callId: String): AsyncToolCompletion {
        tool.running(callId)?.get(5, TimeUnit.SECONDS)
        waitUntil { completions.any { it.callId == callId } }
        return completions.first { it.callId == callId }
    }

    @Nested
    inner class PendingReply {

        @Test
        fun `answers at once while the tool is still running`() {
            val tool = asyncTool()
            val started = System.nanoTime()
            val result = tool.call("""{"prompt":"cat"}""")
            val elapsedMs = (System.nanoTime() - started) / 1_000_000

            assertEquals("r1", callId(result))
            assertTrue(elapsedMs < 1_000, "returned in ${elapsedMs}ms")
            assertEquals(1, tool.runningCount())
            assertTrue(completions.isEmpty())
        }

        @Test
        fun `pending reply is valid JSON naming the tool and its input and telling the model not to call again`() {
            val json = objectMapper.readTree((asyncTool().call("""{"prompt":"a \"cat\""}""") as Tool.Result.Text).content)
            assertEquals("render_image", json["tool"].asString())
            assertEquals("a \"cat\"", json["input"]["prompt"].asString())
            assertTrue(json["message"].asString().contains("Do not call the tool again"))
        }

        @Test
        fun `input that is not JSON still gives a valid pending reply`() {
            val json = objectMapper.readTree((asyncTool().call("draw \"it\" {") as Tool.Result.Text).content)
            assertEquals("draw \"it\" {", json["input"].asString())
        }

        @Test
        fun `blank input still gives a valid pending reply`() {
            val json = objectMapper.readTree((asyncTool().call("") as Tool.Result.Text).content)
            assertEquals("", json["input"].asString())
        }

        @Test
        fun `never returns the pending reply directly but keeps provider metadata`() {
            val direct = Tool.of(
                "render_image",
                "Renders an image",
                Tool.Metadata.create(returnDirect = true, providerMetadata = mapOf("k" to "v")),
            ) { _ -> Tool.Result.text("done") }
            val metadata = asyncTool(delegate = direct).metadata
            assertFalse(metadata.returnDirect)
            assertEquals(mapOf("k" to "v"), metadata.providerMetadata)
        }

        @Test
        fun `default timeout bounds the background run`() {
            assertEquals(Duration.ofMinutes(5), AsyncTool.DEFAULT_TIMEOUT)
        }

        @Test
        fun `definition keeps name and schema and says the tool runs in the background`() {
            val tool = asyncTool()
            assertEquals(slowTool.definition.name, tool.definition.name)
            assertEquals(slowTool.definition.inputSchema.toJsonSchema(), tool.definition.inputSchema.toJsonSchema())
            assertTrue(tool.definition.description.startsWith(slowTool.definition.description))
            assertTrue(tool.definition.description.contains("callId"))
        }
    }

    @Nested
    inner class Completion {

        @Test
        fun `listener gets the result with the same call id`() {
            val tool = asyncTool()
            val id = callId(tool.call("""{"prompt":"cat"}"""))
            release.countDown()
            val completion = await(tool, id)

            assertEquals(listOf(completion), completions)
            assertEquals("r1", completion.callId)
            assertEquals("render_image", completion.toolName)
            assertEquals("""{"prompt":"cat"}""", completion.input)
            assertEquals(AsyncToolResult.Success("""rendered {"prompt":"cat"}"""), completion.result)
            assertEquals(0, tool.runningCount())
            assertNull(tool.running(id))
        }

        @Test
        fun `follow-up message carries the call id and the result`() {
            val tool = asyncTool()
            val id = callId(tool.call("{}"))
            release.countDown()
            val text = await(tool, id).toUserMessage().content
            assertTrue(text.contains("render_image") && text.contains(id) && text.contains("rendered {}"), text)
        }

        @Test
        fun `tool that throws completes with an error`() {
            val failing = Tool.of("render_image", "Renders an image") { throw IllegalStateException("GPU on fire") }
            val tool = asyncTool(delegate = failing)
            val completion = await(tool, callId(tool.call("{}")))
            assertTrue(completion.isError)
            val error = assertInstanceOf(AsyncToolResult.Error::class.java, completion.result)
            assertInstanceOf(IllegalStateException::class.java, error.cause)
            assertTrue(completion.content.contains("GPU on fire"), completion.content)
            assertEquals(listOf(completion), completions)
        }

        @Test
        fun `tool returning an error result is passed through`() {
            val tool = asyncTool(delegate = Tool.of("render_image", "Renders") { Tool.Result.error("bad prompt") })
            val id = callId(tool.call("{}"))
            val completion = await(tool, id)
            assertEquals(AsyncToolResult.Error("bad prompt"), completion.result)
            assertEquals("Error: bad prompt", completion.content)
        }

        @Test
        fun `artifact results keep their content`() {
            val tool = asyncTool(delegate = Tool.of("render_image", "Renders") { Tool.Result.withArtifact("done", byteArrayOf(1)) })
            val id = callId(tool.call("{}"))
            val completion = await(tool, id)
            assertEquals("done", completion.content)
            val success = assertInstanceOf(AsyncToolResult.Success::class.java, completion.result)
            assertTrue((success.artifact as ByteArray).contentEquals(byteArrayOf(1)))
            assertTrue((completion.artifact as ByteArray).contentEquals(byteArrayOf(1)))
        }

        @Test
        fun `timeout stops a tool that honours interrupts`() {
            val interrupted = CompletableFuture<Boolean>()
            val stuck = Tool.of("render_image", "Renders") { _ ->
                runs.incrementAndGet()
                try {
                    Thread.sleep(30_000)
                    interrupted.complete(false)
                } catch (e: InterruptedException) {
                    interrupted.complete(true)
                }
                Tool.Result.text("late")
            }
            val tool = asyncTool(delegate = stuck, timeout = Duration.ofMillis(200))
            val completion = await(tool, callId(tool.call("{}")))
            assertEquals(AsyncToolResult.Timeout(Duration.ofMillis(200)), completion.result)
            assertTrue(completion.content.contains("timed out after 200ms and was stopped"), completion.content)
            assertTrue(interrupted.get(5, TimeUnit.SECONDS), "delegate was interrupted")
            waitUntil { tool.runningCount() == 0 }
            assertEquals(1, completions.size, "late result is dropped")
        }

        @Test
        fun `completion records how long the tool really ran`() {
            val tool = asyncTool()
            val id = callId(tool.call("{}"))
            Thread.sleep(300)
            release.countDown()
            val completion = await(tool, id)
            assertTrue(completion.runningTime >= Duration.ofMillis(300), "${completion.runningTime}")
        }

        @Test
        fun `failed completion tells the model plainly not to retry`() {
            val failing = Tool.of("render_image", "Renders") { throw IllegalStateException("GPU on fire") }
            val tool = asyncTool(delegate = failing)
            val text = await(tool, callId(tool.call("{}"))).toUserMessage().content
            assertTrue(text.startsWith("Tool 'render_image' FAILED for callId r1"), text)
            assertTrue(text.contains("GPU on fire") && text.contains("not running and was not retried"), text)
            assertTrue(text.contains("do not call it again"), text)
        }

        @Test
        fun `timeout completes with an error while a tool that ignores interrupts is still stuck`() {
            val tool = asyncTool(delegate = stubbornTool, timeout = Duration.ofMillis(200))
            val completion = await(tool, callId(tool.call("{}")))
            assertTrue(completion.isError)
            assertTrue(completion.content.contains("timed out after 200ms"), completion.content)
            waitUntil { interruptsIgnored.get() > 0 }
            assertEquals(1, tool.runningCount(), "the timeout ends the wait, not the tool")
            release.countDown()
            waitUntil { tool.runningCount() == 0 }
            assertEquals(1, completions.size, "no second completion when the stuck tool ends")
        }

        @Test
        fun `repeat after a timeout is refused while the timed-out run is still going`() {
            val tool = asyncTool(delegate = stubbornTool, timeout = Duration.ofMillis(100))
            await(tool, callId(tool.call("""{"prompt":"cat"}""")))
            val repeat = tool.call("""{"prompt":"cat"}""")
            assertInstanceOf(Tool.Result.Error::class.java, repeat)
            assertTrue((repeat as Tool.Result.Error).message.contains("still running"), repeat.message)
            assertEquals(1, runs.get())

            // Once the stuck run ends, the same input may run again
            release.countDown()
            waitUntil { tool.runningCount() == 0 }
            callId(tool.call("""{"prompt":"cat"}"""))
            waitUntil { runs.get() == 2 }
        }

        @Test
        fun `listener runs with the calling agent process and model selection context, off the timer thread`() {
            val process = mockk<AgentProcess>(relaxed = true)
            val userContext = ModelSelectionContext("alice", ProviderCredential("openai", "key"))
            val seen = CompletableFuture<Triple<Boolean, ModelSelectionContext, String>>()
            val tool = asyncTool(
                timeout = Duration.ofMillis(100),
                listener = {
                    seen.complete(Triple(AgentProcess.get() === process, ModelSelectionContextHolder.get(), Thread.currentThread().name))
                },
            )
            ModelSelectionContextHolder.with(userContext) { process.withCurrent { tool.call("{}") } }
            val (sawProcess, sawContext, thread) = seen.get(5, TimeUnit.SECONDS)
            assertTrue(sawProcess, "listener should see the agent process of the call")
            assertEquals(userContext, sawContext, "listener should see the model selection context of the call")
            // The asyncer's pool (Executors.newCachedThreadPool), not a timer or common-pool thread
            assertTrue(thread.startsWith("pool-"), thread)
        }

        @Test
        fun `slow listener after a timeout does not delay another tool's timeout`() {
            val slowListenerStarted = CountDownLatch(1)
            val first = asyncTool(
                timeout = Duration.ofMillis(100),
                listener = { slowListenerStarted.countDown(); Thread.sleep(1_000) },
            )
            first.call("{}")
            assertTrue(slowListenerStarted.await(5, TimeUnit.SECONDS))
            val firedAfterMs = CompletableFuture<Long>()
            val started = System.nanoTime()
            asyncTool(timeout = Duration.ofMillis(100), listener = {
                firedAfterMs.complete((System.nanoTime() - started) / 1_000_000)
            }).call("{}")
            val ms = firedAfterMs.get(5, TimeUnit.SECONDS)
            assertTrue(ms < 800, "second timeout fired after ${ms}ms")
        }

        @Test
        fun `listener that throws does not lose the result or block later calls`() {
            val tool = asyncTool(listener = { throw IllegalStateException("listener bug") })
            release.countDown()
            val first = tool.running(callId(tool.call("{}")))
            // The tool may already have finished; either way a later call must work
            first?.get(5, TimeUnit.SECONDS)
            val second = callId(tool.call("{}"))
            assertNotEquals("r1", second)
        }

        @Test
        fun `context reaches the delegate`() {
            val seen = CompletableFuture<String?>()
            val delegate = Tool.of("render_image", "Renders") { _, context: ToolCallContext ->
                seen.complete(context.get("tenant"))
                Tool.Result.text("ok")
            }
            val tool = asyncTool(delegate = delegate)
            val id = callId(tool.call("{}", ToolCallContext.of("tenant" to "acme")))
            assertEquals("acme", seen.get(5, TimeUnit.SECONDS))
            assertEquals("acme", await(tool, id).context.get<String>("tenant"))
        }
    }

    @Nested
    inner class AgentProcessContext {

        private val blackboard = mockk<Blackboard>(relaxed = true)
        private val agentProcess = mockk<AgentProcess>(relaxed = true).also {
            every { it.blackboard } returns blackboard
        }

        @Test
        fun `completion carries the calling agent process`() {
            release.countDown()
            val tool = asyncTool()
            val id = agentProcess.withCurrent { callId(tool.call("{}")) }
            assertSame(agentProcess, await(tool, id).agentProcess)
        }

        @Test
        fun `listener has no process when the call had none`() {
            val seen = CompletableFuture<AgentProcess?>()
            val tool = asyncTool(listener = { seen.complete(AgentProcess.get()); completions += it })
            release.countDown()
            val id = callId(tool.call("{}"))
            assertNull(seen.get(5, TimeUnit.SECONDS))
            assertNull(await(tool, id).agentProcess)
        }

        @Test
        fun `artifact sink inside the async tool puts the real artifact on the blackboard`() {
            val image = Tool.of("render_image", "Renders") { Tool.Result.withArtifact("done", "cat.png") }
            val tool = asyncTool(delegate = ArtifactSinkingTool(image, String::class.java, BlackboardSink))
            val id = agentProcess.withCurrent { callId(tool.call("{}")) }
            assertEquals("cat.png", await(tool, id).artifact)
            verify(timeout = 5_000) { blackboard.addObject("cat.png") }
        }

        @Test
        fun `artifact sink outside the async tool only sees the pending reply`() {
            val image = Tool.of("render_image", "Renders") { Tool.Result.withArtifact("done", "cat.png") }
            val outside = ArtifactSinkingTool(asyncTool(delegate = image), String::class.java, BlackboardSink)
            val pending = agentProcess.withCurrent { outside.call("{}") }
            assertInstanceOf(Tool.Result.Text::class.java, pending)
            waitUntil { completions.size == 1 }
            verify(exactly = 0) { blackboard.addObject(any()) }
        }
    }

    @Nested
    inner class Cancel {

        @Test
        fun `cancel stops the tool and completes with an error`() {
            val interrupted = AtomicBoolean()
            val stuck = Tool.of("render_image", "Renders") { _ ->
                runs.incrementAndGet()
                try {
                    Thread.sleep(30_000)
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                }
                Tool.Result.text("late")
            }
            val tool = asyncTool(delegate = stuck)
            val id = callId(tool.call("{}"))
            waitUntil { runs.get() == 1 }
            assertTrue(tool.cancel(id))
            val completion = await(tool, id)
            assertTrue(completion.isError)
            assertEquals(AsyncToolResult.Cancelled, completion.result)
            assertTrue(completion.content.contains("was cancelled"), completion.content)
            waitUntil { interrupted.get() }
            waitUntil { tool.runningCount() == 0 }
            assertEquals(1, completions.size)
        }

        @Test
        fun `cancel before the tool started means it never runs`() {
            val single = Executors.newSingleThreadExecutor()
            val busy = CountDownLatch(1)
            try {
                single.submit { busy.await(10, TimeUnit.SECONDS) }
                val tool = asyncTool(asyncer = ExecutorAsyncer(single))
                val id = callId(tool.call("{}"))
                assertTrue(tool.cancel(id))
                busy.countDown()
                assertTrue(await(tool, id).isError)
                waitUntil { tool.runningCount() == 0 }
                assertEquals(0, runs.get(), "a call cancelled while queued must not run the tool")
            } finally {
                single.shutdownNow()
            }
        }

        @Test
        fun `concurrent stops pick one winner and a stuck run stays refused`() {
            repeat(20) { i ->
                val tool = asyncTool(delegate = stubbornTool, onePendingPerTool = true)
                val id = callId(tool.call("{}"))
                waitUntil { runs.get() == i + 1 }
                val start = CountDownLatch(1)
                val wins = (1..4).map { CompletableFuture.supplyAsync({ start.await(); tool.cancel(id) }, executor) }
                start.countDown()
                assertEquals(1, wins.count { it.get(5, TimeUnit.SECONDS) }, "exactly one stop wins")
                await(tool, id)
                // The stubborn tool is still running: a repeat must be refused, not told it joined
                assertInstanceOf(Tool.Result.Error::class.java, tool.call("{}"))
            }
        }

        @Test
        fun `cancel of an unknown or finished call returns false`() {
            val tool = asyncTool()
            assertFalse(tool.cancel("nope"))
            release.countDown()
            val id = callId(tool.call("{}"))
            await(tool, id)
            assertFalse(tool.cancel(id))
        }

        @Test
        fun `same input after cancel starts a new run once the tool ended`() {
            val tool = asyncTool()
            val first = callId(tool.call("{}"))
            waitUntil { runs.get() == 1 }
            assertTrue(tool.cancel(first))
            await(tool, first)
            waitUntil { tool.runningCount() == 0 }
            val second = callId(tool.call("{}"))
            assertNotEquals(first, second)
            release.countDown()
            await(tool, second)
            assertEquals(2, runs.get())
        }

        @Test
        fun `cancel does not start the failure cooldown`() {
            val tool = asyncTool(failureCooldown = Duration.ofMinutes(1))
            val first = callId(tool.call("{}"))
            waitUntil { runs.get() == 1 }
            assertTrue(tool.cancel(first))
            await(tool, first)
            waitUntil { tool.runningCount() == 0 }
            assertInstanceOf(Tool.Result.Text::class.java, tool.call("{}"))
        }

        @Test
        fun `interrupt does not leak to the next task on the pooled thread`() {
            val single = Executors.newSingleThreadExecutor()
            try {
                val tool = asyncTool(asyncer = ExecutorAsyncer(single))
                val id = callId(tool.call("{}"))
                waitUntil { runs.get() == 1 }
                assertTrue(tool.cancel(id))
                await(tool, id)
                val nextSawInterrupt = single.submit<Boolean> { Thread.currentThread().isInterrupted }
                assertFalse(nextSawInterrupt.get(5, TimeUnit.SECONDS))
            } finally {
                single.shutdownNow()
            }
        }
    }

    @Nested
    inner class OnePendingPerTool {

        @Test
        fun `reworded call while one is pending joins it`() {
            val tool = asyncTool(onePendingPerTool = true)
            val first = callId(tool.call("""{"prompt":"cat"}"""))
            val second = tool.call("""{"prompt":"a cute cat, quickly please"}""")
            assertEquals(first, callId(second))
            val json = objectMapper.readTree((second as Tool.Result.Text).content)
            assertEquals("cat", json["input"]["prompt"].asString(), "reply shows the input of the run it joined")
            assertTrue(json["message"].asString().contains("joined it"))
            release.countDown()
            await(tool, first)
            assertEquals(1, runs.get())
            assertEquals(1, completions.size)
        }

        @Test
        fun `after the pending call ends a new call starts a new run`() {
            val tool = asyncTool(onePendingPerTool = true)
            release.countDown()
            val first = callId(tool.call("""{"prompt":"cat"}"""))
            await(tool, first)
            waitUntil { tool.runningCount() == 0 }
            val second = callId(tool.call("""{"prompt":"dog"}"""))
            assertNotEquals(first, second)
            await(tool, second)
            assertEquals(2, runs.get())
        }

        @Test
        fun `is on by default`() {
            val tool = AsyncTool(slowTool, asyncer, listener)
            val a = callId(tool.call("""{"prompt":"cat"}"""))
            assertEquals(a, callId(tool.call("""{"prompt":"dog"}""")))
            assertEquals(1, tool.runningCount())
        }
    }

    @Nested
    inner class FailureCooldown {

        private val failing = Tool.of("render_image", "Renders") { _ ->
            runs.incrementAndGet()
            throw IllegalStateException("GPU on fire")
        }

        @Test
        fun `call right after a failure is refused and does not run the tool`() {
            val tool = asyncTool(delegate = failing, failureCooldown = Duration.ofMinutes(1))
            await(tool, callId(tool.call("""{"prompt":"cat"}""")))
            val again = tool.call("""{"prompt":"cat, try again"}""")
            assertInstanceOf(Tool.Result.Error::class.java, again)
            val message = (again as Tool.Result.Error).message
            assertTrue(message.contains("FAILED moments ago (callId r1)") && message.contains("GPU on fire"), message)
            assertTrue(message.contains("do not call it again"), message)
            assertEquals(1, runs.get())
        }

        @Test
        fun `tool runs again once the cooldown passed`() {
            val tool = asyncTool(delegate = failing, failureCooldown = Duration.ofMillis(300))
            await(tool, callId(tool.call("{}")))
            Thread.sleep(400)
            callId(tool.call("{}"))
            waitUntil { runs.get() == 2 }
        }

        @Test
        fun `timeout counts as a failure`() {
            val tool = asyncTool(timeout = Duration.ofMillis(100), failureCooldown = Duration.ofMinutes(1))
            await(tool, callId(tool.call("{}")))
            waitUntil { tool.runningCount() == 0 }
            val again = tool.call("{}")
            assertInstanceOf(Tool.Result.Error::class.java, again)
            assertTrue((again as Tool.Result.Error).message.contains("timed out"), again.message)
            assertEquals(1, runs.get())
        }

        @Test
        fun `is on by default`() {
            assertEquals(Duration.ofSeconds(30), AsyncTool.DEFAULT_FAILURE_COOLDOWN)
            val tool = AsyncTool(failing, asyncer, listener)
            val id = callId(tool.call("{}"))
            waitUntil { completions.any { it.callId == id } }
            assertInstanceOf(Tool.Result.Error::class.java, tool.call("{}"))
            assertEquals(1, runs.get())
        }
    }

    /** Guards are kept per agent process, so callers sharing one AsyncTool instance never join or block each other. */
    @Nested
    inner class PerAgentProcess {

        private fun process(id: String) = mockk<AgentProcess>(relaxed = true).also { every { it.id } returns id }

        private val alice = process("alice")
        private val bob = process("bob")

        private val failing = Tool.of("render_image", "Renders") { _ ->
            runs.incrementAndGet()
            throw IllegalStateException("GPU on fire")
        }

        @Test
        fun `two processes with the same input get two runs`() {
            val tool = asyncTool()
            val a = alice.withCurrent { callId(tool.call("""{"prompt":"cat"}""")) }
            val b = bob.withCurrent { callId(tool.call("""{"prompt":"cat"}""")) }
            assertNotEquals(a, b, "bob must not join alice's call")
            release.countDown()
            assertSame(alice, await(tool, a).agentProcess)
            assertSame(bob, await(tool, b).agentProcess)
            assertEquals(2, runs.get())
        }

        @Test
        fun `with one pending per tool, two processes with different inputs both run`() {
            val tool = asyncTool(onePendingPerTool = true)
            val a = alice.withCurrent { callId(tool.call("""{"prompt":"cat"}""")) }
            val b = bob.withCurrent { callId(tool.call("""{"prompt":"dog"}""")) }
            assertNotEquals(a, b)
            release.countDown()
            assertEquals("""{"prompt":"dog"}""", await(tool, b).input)
            await(tool, a)
            assertEquals(2, runs.get())
        }

        @Test
        fun `with one pending per tool, a reworded call in the same process still joins`() {
            val tool = asyncTool(onePendingPerTool = true)
            val first = alice.withCurrent { callId(tool.call("""{"prompt":"cat"}""")) }
            val again = alice.withCurrent { callId(tool.call("""{"prompt":"a cute cat, quickly please"}""")) }
            assertEquals(first, again)
            release.countDown()
            await(tool, first)
            assertEquals(1, runs.get())
        }

        @Test
        fun `a failure in one process does not block another`() {
            val tool = asyncTool(delegate = failing, failureCooldown = Duration.ofMinutes(1))
            await(tool, alice.withCurrent { callId(tool.call("{}")) })
            assertInstanceOf(Tool.Result.Error::class.java, alice.withCurrent { tool.call("{}") }, "alice is still cooling down")
            val bobsCall = bob.withCurrent { tool.call("{}") }
            assertInstanceOf(Tool.Result.Text::class.java, bobsCall, "bob is not blocked by alice's failure")
            await(tool, callId(bobsCall))
            assertEquals(2, runs.get())
        }

        @Test
        fun `calls without an agent process share one scope`() {
            val tool = asyncTool(onePendingPerTool = true)
            val a = callId(tool.call("""{"prompt":"cat"}"""))
            assertEquals(a, callId(tool.call("""{"prompt":"dog"}""")))
            val inProcess = alice.withCurrent { callId(tool.call("""{"prompt":"dog"}""")) }
            assertNotEquals(a, inProcess, "a call in a process does not join a call made outside any process")
            release.countDown()
            await(tool, a); await(tool, inProcess)
            assertEquals(2, runs.get())
        }
    }

    @Nested
    inner class NoDuplicateRuns {

        @Test
        fun `same input while running joins the running call`() {
            val tool = asyncTool()
            val first = callId(tool.call("""{"prompt":"cat"}"""))
            val second = tool.call("""{"prompt":"cat"}""")
            assertEquals(first, callId(second))
            assertTrue((second as Tool.Result.Text).content.contains("already running"))

            release.countDown()
            await(tool, first)
            assertEquals(1, runs.get())
            assertEquals(1, completions.size)
        }

        @Test
        fun `same arguments in another key order or spacing join the running call`() {
            val tool = asyncTool()
            val first = callId(tool.call("""{"prompt":"cat","size":1}"""))
            assertEquals(first, callId(tool.call("""{"size":1,"prompt":"cat"}""")))
            assertEquals(first, callId(tool.call("""{ "prompt": "cat", "size": 1 }""")))
            release.countDown()
            await(tool, first)
            assertEquals(1, runs.get())
        }

        @Test
        fun `different inputs run separately`() {
            val tool = asyncTool()
            val a = callId(tool.call("""{"prompt":"cat"}"""))
            val b = callId(tool.call("""{"prompt":"dog"}"""))
            assertNotEquals(a, b)
            release.countDown()
            await(tool, a); await(tool, b)
            assertEquals(2, runs.get())
            assertEquals(setOf(a, b), completions.map { it.callId }.toSet())
        }

        @Test
        fun `same input after the run finished starts a new run`() {
            val tool = asyncTool()
            release.countDown()
            val first = callId(tool.call("{}"))
            tool.running(first)?.get(5, TimeUnit.SECONDS)
            waitUntil { completions.size == 1 }
            val second = callId(tool.call("{}"))
            assertNotEquals(first, second)
            waitUntil { completions.size == 2 }
            assertEquals(2, runs.get())
        }

        @Test
        fun `many threads calling with the same input run the tool once`() {
            val tool = asyncTool()
            val callers = Executors.newFixedThreadPool(16)
            try {
                val go = CountDownLatch(1)
                val futures = (1..64).map {
                    callers.submit<String> { go.await(); callId(tool.call("""{"prompt":"cat"}""")) }
                }
                go.countDown()
                val callIds = futures.map { it.get(5, TimeUnit.SECONDS) }.toSet()
                assertEquals(setOf("r1"), callIds)
                release.countDown()
                await(tool, "r1")
                assertEquals(1, runs.get())
                assertEquals(1, completions.size)
            } finally {
                callers.shutdownNow()
            }
        }
    }

    @Nested
    inner class Threads {

        /** A tool blocked in an interruptible sleep; records whether the interrupt reached it. */
        private fun sleeper(interrupted: AtomicBoolean, onVirtual: AtomicBoolean = AtomicBoolean()) =
            Tool.of("render_image", "Renders") { _ ->
                runs.incrementAndGet()
                onVirtual.set(Thread.currentThread().isVirtual)
                try {
                    Thread.sleep(30_000)
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                }
                Tool.Result.text("late")
            }

        private fun cancelInterrupts(pool: ExecutorService, virtual: Boolean) {
            try {
                val interrupted = AtomicBoolean()
                val onVirtual = AtomicBoolean()
                val tool = asyncTool(delegate = sleeper(interrupted, onVirtual), asyncer = ExecutorAsyncer(pool))
                val id = callId(tool.call("{}"))
                waitUntil { runs.get() == 1 }
                assertTrue(tool.cancel(id))
                assertEquals(AsyncToolResult.Cancelled, await(tool, id).result)
                waitUntil { interrupted.get() }
                assertEquals(virtual, onVirtual.get())
                waitUntil { tool.runningCount() == 0 }
            } finally {
                pool.shutdownNow()
            }
        }

        @Test
        fun `cancel interrupts a tool on a platform thread`() =
            cancelInterrupts(Executors.newCachedThreadPool(), virtual = false)

        @Test
        fun `cancel interrupts a tool on a virtual thread`() =
            cancelInterrupts(Executors.newVirtualThreadPerTaskExecutor(), virtual = true)

        @Test
        fun `timeout also bounds a run the executor puts on the caller's thread`() {
            // What a saturated executor with CallerRunsPolicy does: run the task on the submitting thread
            val callerRuns = ExecutorAsyncer { task -> task.run() }
            val interrupted = AtomicBoolean()
            val tool = asyncTool(delegate = sleeper(interrupted), asyncer = callerRuns, timeout = Duration.ofMillis(200))
            val caller = CompletableFuture.supplyAsync({
                val reply = tool.call("{}")
                reply to Thread.currentThread().isInterrupted
            }, executor)
            val (reply, callerLeftInterrupted) = caller.get(5, TimeUnit.SECONDS)
            val completion = await(tool, callId(reply))
            assertEquals(AsyncToolResult.Timeout(Duration.ofMillis(200)), completion.result)
            assertTrue(interrupted.get(), "the timeout interrupted the run on the caller's thread")
            assertFalse(callerLeftInterrupted, "the interrupt does not leak to the caller")
        }

        @Test
        fun `a call that joins a start the asyncer then refuses gets an error, not a pending reply`() {
            val submitted = CountDownLatch(1)
            val refuse = CountDownLatch(1)
            val refusingLater = object : Asyncer {
                override fun <T> async(block: () -> T): CompletableFuture<T> {
                    submitted.countDown()
                    refuse.await(5, TimeUnit.SECONDS)
                    throw RejectedExecutionException("pool full")
                }
                override fun <T, R> parallelMap(items: Collection<T>, maxConcurrency: Int, transform: (t: T) -> R) =
                    items.map(transform)
            }
            val tool = asyncTool(asyncer = refusingLater, onePendingPerTool = true, timeout = Duration.ofMillis(100))
            val first = CompletableFuture.supplyAsync({ tool.call("""{"prompt":"cat"}""") }, executor)
            assertTrue(submitted.await(5, TimeUnit.SECONDS))
            val joiner = CompletableFuture.supplyAsync({ tool.call("""{"prompt":"cat, please"}""") }, executor)
            Thread.sleep(100)
            assertFalse(joiner.isDone, "the joiner waits until the start is accepted or refused")
            refuse.countDown()
            assertInstanceOf(Tool.Result.Error::class.java, first.get(5, TimeUnit.SECONDS))
            assertInstanceOf(Tool.Result.Error::class.java, joiner.get(5, TimeUnit.SECONDS))
            Thread.sleep(300)
            assertTrue(completions.isEmpty(), "nothing was started, so nothing completes or times out")
            assertEquals(0, tool.runningCount())
        }
    }

    @Nested
    inner class AsyncerRefuses {

        @Test
        fun `refused start answers with an error and leaves nothing running`() {
            val refusing = object : Asyncer {
                override fun <T> async(block: () -> T): CompletableFuture<T> = throw RejectedExecutionException("pool full")
                override fun <T, R> parallelMap(items: Collection<T>, maxConcurrency: Int, transform: (t: T) -> R) =
                    items.map(transform)
            }
            val tool = asyncTool(asyncer = refusing, timeout = Duration.ofMillis(50))
            val result = tool.call("{}")
            assertInstanceOf(Tool.Result.Error::class.java, result)
            assertTrue((result as Tool.Result.Error).message.contains("pool full"))
            assertEquals(0, tool.runningCount())
            assertEquals(0, runs.get())
            Thread.sleep(200)
            assertTrue(completions.isEmpty(), "a refused start must not time out later")
        }
    }

    /**
     * Load level: [CALLERS] (50) calls are released together by one latch onto a pool of [POOL_THREADS] (2)
     * threads with [QUEUE_SLOTS] (2) queue slots, so 46 calls arrive over capacity.
     * - AbortPolicy: the extra calls get an error, never an exception; at most 4 are accepted, at most 2 run
     *   at once, each accepted call completes exactly once, and refusals do not start the failure cooldown.
     * - CallerRunsPolicy with a [CALLER_RUNS_TIMEOUT] (300 ms) timeout: every call is accepted and times out
     *   exactly once, including the runs on the callers' own threads.
     * - A burst of 50 reworded repeats with onePendingPerTool: one run, one call id, one completion.
     */
    @Nested
    inner class UnderLoad {

        private val callers = Executors.newFixedThreadPool(CALLERS)

        @AfterEach
        fun stopCallers() {
            release.countDown()
            callers.shutdownNow()
        }

        /** Counts runs in flight and the most seen at once, around [slowTool]. */
        private fun counting(inFlight: AtomicInteger, maxInFlight: AtomicInteger) =
            Tool.of("render_image", "Renders an image") { input ->
                maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                try {
                    slowTool.call(input)
                } finally {
                    inFlight.decrementAndGet()
                }
            }

        /** Starts [CALLERS] calls at the same moment; each returns the reply or the exception it threw. */
        private fun callAllAtOnce(call: (Int) -> Tool.Result): List<Any> {
            val start = CountDownLatch(1)
            val futures = (1..CALLERS).map { n ->
                CompletableFuture.supplyAsync({
                    start.await()
                    try {
                        call(n)
                    } catch (e: Throwable) {
                        e
                    }
                }, callers)
            }
            start.countDown()
            return futures.map { it.get(10, TimeUnit.SECONDS) }
        }

        private fun pool(policy: RejectedExecutionHandler) =
            ThreadPoolExecutor(
                POOL_THREADS, POOL_THREADS, 0, TimeUnit.SECONDS, ArrayBlockingQueue(QUEUE_SLOTS), policy,
            )

        @Test
        fun `a full pool refuses the extra calls with an error, and every accepted call completes once`() {
            val pool = pool(ThreadPoolExecutor.AbortPolicy())
            try {
                val inFlight = AtomicInteger()
                val maxInFlight = AtomicInteger()
                val tool = asyncTool(
                    delegate = counting(inFlight, maxInFlight),
                    asyncer = ExecutorAsyncer(pool),
                    failureCooldown = Duration.ofSeconds(30),
                )
                val replies = callAllAtOnce { n -> tool.call("""{"prompt":"image $n"}""") }

                assertTrue(replies.none { it is Throwable }, "no call throws: $replies")
                val (refused, pending) = replies.map { it as Tool.Result }.partition { it is Tool.Result.Error }
                val ids = pending.map { callId(it) }
                val capacity = POOL_THREADS + QUEUE_SLOTS
                assertTrue(ids.size in 1..capacity, "threads + queue slots accept at most $capacity, got ${ids.size}")
                assertEquals(CALLERS, ids.size + refused.size)
                assertEquals(ids.size, ids.toSet().size, "each accepted call has its own call id")

                release.countDown()
                waitUntil { completions.size == ids.size && tool.runningCount() == 0 }
                assertTrue(maxInFlight.get() <= POOL_THREADS, "never more runs than pool threads, saw ${maxInFlight.get()}")
                assertEquals(ids.toSet(), completions.map { it.callId }.toSet(), "only accepted calls complete")
                assertEquals(ids.size, completions.size, "exactly one completion per accepted call")
                assertTrue(completions.all { it.result is AsyncToolResult.Success })
                assertTrue(ids.all { tool.running(it) == null })

                // A refused start is not a failed run, so it does not start the failure cooldown
                val next = tool.call("""{"prompt":"after the load"}""")
                assertInstanceOf(Tool.Result.Text::class.java, next, "not refused by the cooldown: $next")
            } finally {
                pool.shutdownNow()
            }
        }

        @Test
        fun `with caller-runs every call completes once and the timeout bounds runs on caller threads`() {
            val pool = pool(ThreadPoolExecutor.CallerRunsPolicy())
            try {
                val timeout = CALLER_RUNS_TIMEOUT
                val tool = asyncTool(asyncer = ExecutorAsyncer(pool), timeout = timeout)
                // The tool never gets released: only the timeout can end each run
                val replies = callAllAtOnce { n -> tool.call("""{"prompt":"image $n"}""") }

                assertTrue(replies.none { it is Throwable }, "no call throws: $replies")
                val ids = replies.map { callId(it as Tool.Result) }
                assertEquals(CALLERS, ids.toSet().size, "every call was accepted with its own call id")
                waitUntil { completions.size == CALLERS && tool.runningCount() == 0 }
                assertEquals(ids.toSet(), completions.map { it.callId }.toSet())
                assertTrue(completions.all { it.result == AsyncToolResult.Timeout(timeout) }, "all timed out: $completions")
                assertTrue(runs.get() > POOL_THREADS + QUEUE_SLOTS, "most runs happened on the callers' threads, runs=${runs.get()}")
            } finally {
                pool.shutdownNow()
            }
        }

        @Test
        fun `a burst of repeated calls runs the tool once and shares one call id`() {
            val tool = asyncTool(onePendingPerTool = true)
            val replies = callAllAtOnce { n -> tool.call("""{"prompt":"cat, try $n"}""") }

            assertTrue(replies.none { it is Throwable }, "no call throws: $replies")
            val ids = replies.map { callId(it as Tool.Result) }.toSet()
            assertEquals(1, ids.size, "all calls joined one call: $ids")
            release.countDown()
            await(tool, ids.single())
            assertEquals(1, runs.get())
            assertEquals(1, completions.size)
            assertEquals(0, tool.runningCount())
        }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met in 5s" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val CALLERS = 50
        const val POOL_THREADS = 2
        const val QUEUE_SLOTS = 2
        val CALLER_RUNS_TIMEOUT: Duration = Duration.ofMillis(300)
    }
}
