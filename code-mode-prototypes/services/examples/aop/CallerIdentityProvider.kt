package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.concurrent.DelegatingSecurityContextCallable
import org.springframework.security.core.context.SecurityContextHolder
import java.util.concurrent.Callable

/** Test-only. Project the synthetic principal and its applicable authority on the host, per attempt. */
internal class CallerIdentityProvider(
    private val delegate: SandboxProvider,
    private val trace: CallTrace,
) : SandboxProvider by delegate {
    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        val caller = SecurityContextHolder.getContext().authentication
        val identity = caller?.takeIf { it.isAuthenticated }?.let {
            UsernamePasswordAuthenticationToken.authenticated(it.name, null,
                it.authorities.filter { grant -> grant.authority == "renewal:apply" })
        }
        return delegate.start(attempt, HostPort { operation, args ->
            trace.record("before-scope")
            val context = SecurityContextHolder.createEmptyContext().apply { authentication = identity }
            try {
                DelegatingSecurityContextCallable(Callable { port.call(operation, args) }, context).call()
            } finally {
                trace.record("after-scope")
            }
        })
    }
}
