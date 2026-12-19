package com.embabel.agent.codemode.prototype.services.examples

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.spi.*
import com.embabel.agent.codemode.prototype.services.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@Timeout(10)
class ServiceDisconnectTest {
    class Printer {
        var issued = 0
        @CodeModeRead fun size() = issued
        @CodeModeWrite fun issue() = ++issued
    }

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `a worker lost during the service grant cannot trigger a later print`(mode: CallbackThread) {
        val checking = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val printer = Printer()
        val catalog = ServiceCatalog.of(printer).allowWrite(Printer::issue) {
            checking.countDown()
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            true
        }
        val env = ServiceEnvironment(catalog, Unit::class.java, Int::class.java)
            .withAssessment { _, _, _ -> fail("No result to assess") }
        val provider = object : SandboxProvider {
            override val profile = Profile("fixture", Control.entries.toSet())
            lateinit var callback: FutureTask<Unit>
            override fun start(attempt: Attempt, port: HostPort) = object : AttemptHandle {
                override fun await(): AttemptEnd {
                    callback = FutureTask {
                        try {
                            port.call("printer.issue", "{}")
                        } catch (_: IOException) {
                            // Caller dispatch releases the relay as soon as the transport disconnects.
                        }
                        Unit
                    }
                    Thread.startVirtualThread(callback)
                    assertTrue(checking.await(2, TimeUnit.SECONDS))
                    return AttemptEnd.Lost
                }
                override fun requestStop() = Unit
                override fun close() = closing.countDown()
            }
        }
        val outcome = ServiceSandbox(provider, mode).run(env, env.program("fixture"), Unit)
        provider.callback.get(2, TimeUnit.SECONDS)
        assertEquals(0, printer.issued)
        assertEquals(Status.INDETERMINATE, outcome.status)
        assertFalse(outcome.writeMayHaveRun)
        assertEquals(Disposition.DENIED, outcome.receipts.single().disposition)
    }
}
