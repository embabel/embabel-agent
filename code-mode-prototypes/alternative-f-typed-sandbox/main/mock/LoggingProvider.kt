package com.embabel.agent.codemode.prototype.f.mock

import com.embabel.agent.codemode.prototype.f.api.Control
import com.embabel.agent.codemode.prototype.f.spi.Attempt
import com.embabel.agent.codemode.prototype.f.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.f.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.f.spi.HostPort
import com.embabel.agent.codemode.prototype.f.spi.Profile
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider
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
