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
package com.embabel.agent.sandbox.docker

import com.embabel.agent.sandbox.SandboxConfig
import com.embabel.agent.sandbox.SandboxSession
import io.mockk.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class DockerSessionAdmissionTest {
    private val config = SandboxConfig(enabled = true, image = "test-image")
    private val workers = Executors.newFixedThreadPool(3)
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val starts = AtomicInteger()
    private lateinit var manager: DockerSandboxSessionManager

    @BeforeEach
    fun interceptDocker() = mockkConstructor(ProcessBuilder::class)

    @AfterEach
    fun cleanup() {
        release.countDown()
        workers.shutdown()
        try {
            if (!workers.awaitTermination(10, TimeUnit.SECONDS)) workers.shutdownNow()
            if (::manager.isInitialized) manager.closeAll()
        } finally {
            unmockkConstructor(ProcessBuilder::class)
        }
    }

    private fun process(exit: Int = 0, stdout: String = "0123456789abcdef\n", beforeExit: () -> Unit = {}): Process {
        val process = mockk<Process>(relaxed = true)
        every { process.inputStream } returns ByteArrayInputStream(stdout.toByteArray())
        every { process.errorStream } returns ByteArrayInputStream("startup diagnostic".toByteArray())
        every { process.waitFor() } answers { beforeExit(); exit }
        every { process.exitValue() } returns exit
        every { process.waitFor(any<Long>(), any<TimeUnit>()) } returns true
        return process
    }

    @Nested
    inner class Cleanup {
        @Test
        fun `failed removal keeps the session unavailable and reserves its quota until retry succeeds`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 5)
            every { anyConstructed<ProcessBuilder>().start() } answers {
                when (starts.incrementAndGet()) {
                    2, 4 -> process(exit = 1) // Removal fails on close and on the first admission retry.
                    else -> process()
                }
            }
            val session = manager.create("existing", config, owner = "alice") as DockerSandboxSession
            val containerId = session.containerId

            manager.closeAll()

            assertEquals(containerId, session.containerId)
            assertTrue(session.cleanupPending)
            assertNull(manager.get(session.id))
            assertTrue(manager.list("alice").isEmpty())
            assertFailsWith<IllegalStateException> { session.pause() }
            val limit = assertFailsWith<IllegalStateException> { manager.create("too-early", config, owner = "alice") }
            assertContains(limit.message!!, "Maximum sessions per owner")
            assertEquals(5, starts.get()) // One start, two removals and two presence checks.
            assertTrue(session.cleanupPending)

            val replacement = manager.create("replacement", config, owner = "alice")
            assertEquals(SandboxSession.SessionState.CLOSED, session.state)
            assertNull(session.containerId)
            assertEquals(listOf(replacement), manager.list("alice"))
        }

        @Test
        fun `owner quota recovery does not pause another owner's idle session`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 5)
            every { anyConstructed<ProcessBuilder>().start() } answers {
                starts.incrementAndGet()
                process()
            }
            val other = manager.create("idle", config, owner = "bob", ttl = kotlin.time.Duration.ZERO)
            manager.create("active", config, owner = "alice")

            assertFailsWith<IllegalStateException> { manager.create("full", config, owner = "alice") }
            assertEquals(SandboxSession.SessionState.ACTIVE, other.state)
            assertEquals(2, starts.get())
        }

        @Test
        fun `global admission retries pending removal before starting a different owner`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 1)
            every { anyConstructed<ProcessBuilder>().start() } answers {
                process(exit = if (starts.incrementAndGet() == 2) 1 else 0)
            }
            val session = manager.create("existing", config, owner = "alice")
            manager.closeAll()

            val replacement = manager.create("replacement", config, owner = "bob")
            assertEquals(SandboxSession.SessionState.CLOSED, session.state)
            assertEquals(listOf(replacement), manager.list())
            assertEquals(5, starts.get())
        }

        @Test
        fun `timeout retains the container and a later successful removal closes it`() {
            val timedOut = process()
            every { timedOut.waitFor(any<Long>(), any<TimeUnit>()) } returns false
            every { anyConstructed<ProcessBuilder>().start() } answers {
                if (starts.incrementAndGet() == 2) timedOut else process()
            }
            val session = DockerSandboxSession("timeout", config, ttl = kotlin.time.Duration.INFINITE)

            assertContains(assertFailsWith<IOException> { session.close() }.message!!, "timed out")
            assertNotNull(session.containerId)
            assertTrue(session.cleanupPending)
            verify { timedOut.destroyForcibly() }
            session.close()
            assertEquals(SandboxSession.SessionState.CLOSED, session.state)
            assertNull(session.containerId)
        }

        @Test
        fun `successful lookup can confirm an already absent container`() {
            every { anyConstructed<ProcessBuilder>().start() } answers {
                when (starts.incrementAndGet()) {
                    2 -> process(exit = 1)
                    3 -> process(stdout = "")
                    else -> process()
                }
            }
            val session = DockerSandboxSession("absent", config, ttl = kotlin.time.Duration.INFINITE)

            session.close()
            session.close()

            assertEquals(SandboxSession.SessionState.CLOSED, session.state)
            assertEquals(3, starts.get())
        }

        @Test
        fun `a cancelled start with failed removal remains charged until cleanup succeeds`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 5)
            val slow = process {
                entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            }
            every { anyConstructed<ProcessBuilder>().start() } answers {
                when (starts.incrementAndGet()) {
                    1 -> slow
                    2, 3, 4, 5 -> process(exit = 1, stdout = "")
                    else -> process()
                }
            }
            val starting = workers.submit<SandboxSession> { manager.create("slow", config, owner = "alice") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            manager.closeAll()
            release.countDown()

            val cancelled = assertFailsWith<ExecutionException> { starting.get(5, TimeUnit.SECONDS) }.cause
            assertIs<IllegalStateException>(cancelled)
            assertIs<IOException>(cancelled.suppressed.single())
            assertTrue(manager.list("alice").isEmpty())
            assertFailsWith<IllegalStateException> { manager.create("too-early", config, owner = "alice") }

            manager.evictExpired()
            assertEquals(6, starts.get())
            assertNotNull(manager.create("replacement", config, owner = "alice"))
        }
    }

    private fun slowFirstStart() {
        val slow = process {
            entered.countDown()
            check(release.await(20, TimeUnit.SECONDS)) { "Test did not release the slow start" }
        }
        every { anyConstructed<ProcessBuilder>().start() } answers {
            if (starts.incrementAndGet() == 1) slow else process()
        }
    }

    @Nested
    inner class Reservations {
        @Test
        fun `a slow start does not block other owners and in-flight starts count toward total capacity`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 2)
            slowFirstStart()
            val slow = workers.submit<SandboxSession> { manager.create("slow", config, owner = "alice") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(manager.list().isEmpty())
            val fast = workers.submit<SandboxSession> { manager.create("fast", config, owner = "bob") }
                .get(5, TimeUnit.SECONDS)
            assertEquals(listOf(fast), manager.list())
            assertFailsWith<IllegalStateException> { manager.create("full", config, owner = "charlie") }
            release.countDown()
            assertEquals(SandboxSession.SessionState.ACTIVE, slow.get(5, TimeUnit.SECONDS).state)
            assertEquals(2, manager.list().size)
            fast.close()
            assertNotNull(manager.create("replacement", config, owner = "charlie"))
        }

        @Test
        fun `owner quota counts both registered sessions and in-flight starts`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 2, maxTotalSessions = 4)
            slowFirstStart()
            val slow = workers.submit<SandboxSession> { manager.create("slow", config, owner = "alice") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            manager.create("fast", config, owner = "alice")
            assertFailsWith<IllegalStateException> { manager.create("owner-full", config, owner = "alice") }
            assertNotNull(manager.create("other-owner", config, owner = "bob"))
            release.countDown()
            slow.get(5, TimeUnit.SECONDS)
            assertEquals(2, manager.list("alice").size)
        }

        @Test
        fun `anonymous in-flight starts count toward the total quota`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 2)
            slowFirstStart()
            val slow = workers.submit<SandboxSession> { manager.create("slow", config) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNotNull(manager.create("another-anonymous", config))
            assertFailsWith<IllegalStateException> { manager.create("full", config) }
            assertEquals(2, starts.get())
            release.countDown()
            slow.get(5, TimeUnit.SECONDS)
        }
    }

    @Nested
    inner class FailedStarts {
        @Test
        fun `closeAll keeps registered capacity occupied until the container closes`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 1)
            val closing = process()
            every { closing.waitFor(any<Long>(), any<TimeUnit>()) } answers {
                entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
                true
            }
            every { anyConstructed<ProcessBuilder>().start() } answers {
                if (starts.incrementAndGet() == 2) closing else process()
            }
            manager.create("existing", config, owner = "alice")
            val shutdown = workers.submit { manager.closeAll() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFailsWith<IllegalStateException> { manager.create("too-early", config, owner = "bob") }
            release.countDown()
            shutdown.get(5, TimeUnit.SECONDS)
            assertNotNull(manager.create("replacement", config, owner = "bob"))
        }

        @Test
        fun `failure to launch Docker releases global and owner capacity`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 1)
            every { anyConstructed<ProcessBuilder>().start() } answers {
                if (starts.incrementAndGet() == 1) throw IOException("cannot launch Docker")
                process()
            }
            assertFailsWith<IOException> { manager.create("failed", config, owner = "alice") }
            assertNotNull(manager.create("replacement", config, owner = "alice"))
        }

        @Test
        fun `nonzero Docker exit releases global and owner capacity`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 1)
            every { anyConstructed<ProcessBuilder>().start() } answers {
                process(exit = if (starts.incrementAndGet() == 1) 125 else 0)
            }
            assertContains(assertFailsWith<RuntimeException> {
                manager.create("failed", config, owner = "alice")
            }.message!!, "startup diagnostic")
            assertNotNull(manager.create("replacement", config, owner = "alice"))
        }

        @Test
        fun `interrupted startup releases its reservation`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 1)
            val failure = process(beforeExit = { throw InterruptedException("startup interrupted") })
            every { anyConstructed<ProcessBuilder>().start() } answers {
                if (starts.incrementAndGet() == 1) failure else process()
            }
            assertFailsWith<InterruptedException> { manager.create("interrupted", config, owner = "alice") }
            assertNotNull(manager.create("replacement", config, owner = "alice"))
        }

        @Test
        fun `closeAll cancels an in-flight start and closes its eventual container`() {
            manager = DockerSandboxSessionManager(maxSessionsPerOwner = 1, maxTotalSessions = 2)
            slowFirstStart()
            val slow = workers.submit<SandboxSession> { manager.create("slow", config, owner = "alice") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            manager.closeAll()
            assertNotNull(manager.create("new-generation", config, owner = "bob"))
            release.countDown()
            assertIs<IllegalStateException>(assertFailsWith<ExecutionException> {
                slow.get(5, TimeUnit.SECONDS)
            }.cause)
            assertEquals(3, starts.get()) // Two starts and removal of the cancelled container.
            assertTrue(manager.list("alice").isEmpty())
            assertNotNull(manager.create("replacement", config, owner = "alice"))
        }
    }
}
