package com.embabel.agent.codemode.prototype.sandbox.mock

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.Profile
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog

/** Injects a terminal report without executing anything. All profile claims are scripted. */
class LoggingProvider(private val log: FlowLog, private val end: AttemptEnd) : SandboxProvider {
    override val profile = Profile("mock", setOf(Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT))

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        log.mock("LoggingProvider", "scripted profile and terminal report $end")
        return object : AttemptHandle {
            override fun await() = end
            override fun requestStop() = Unit
            override fun close() = Unit
        }
    }
}
