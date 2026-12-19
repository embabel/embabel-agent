package com.embabel.agent.codemode.prototype.services.spring

import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import org.aopalliance.intercept.MethodInterceptor
import org.aopalliance.intercept.MethodInvocation
import org.springframework.aop.Advisor
import org.springframework.aop.ProxyMethodInvocation
import org.springframework.aop.support.DefaultPointcutAdvisor
import org.springframework.aop.support.Pointcuts
import org.springframework.beans.factory.config.BeanDefinition
import org.springframework.context.ApplicationListener
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Fallback
import org.springframework.context.annotation.Role
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException
import org.springframework.security.authorization.AuthorizationDeniedException
import org.springframework.security.authorization.AuthorizationEventPublisher
import org.springframework.security.authorization.AuthorizationResult
import org.springframework.security.authorization.SpringAuthorizationEventPublisher
import org.springframework.security.authorization.event.AuthorizationDeniedEvent
import org.springframework.security.authorization.method.AuthorizationInterceptorsOrder
import org.springframework.security.authorization.method.AuthorizationManagerAfterMethodInterceptor
import org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor
import org.springframework.security.authorization.method.MethodInvocationResult
import org.springframework.util.ClassUtils
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Import alongside @EnableMethodSecurity to correlate synchronous pre/post decisions with the bound invocation. */
class CodeModeMethodSecurity : ApplicationListener<AuthorizationDeniedEvent<*>> {
    @Bean
    @Fallback
    fun codeModeAuthorizationEvents(): AuthorizationEventPublisher =
        // Don't introduce application-wide publication of method arguments or rejected results.
        SpringAuthorizationEventPublisher { event ->
            if (event is AuthorizationDeniedEvent<*>) onApplicationEvent(event)
        }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    fun codeModeMethodObservation(): Advisor {
        val methods = Pointcuts.union(
            AuthorizationManagerBeforeMethodInterceptor.preAuthorize().pointcut,
            AuthorizationManagerAfterMethodInterceptor.postAuthorize().pointcut,
        )
        return DefaultPointcutAdvisor(methods, MethodInterceptor { invocation ->
            Decision.current.get()?.observe(invocation)
            invocation.proceed()
        }).apply { order = AuthorizationInterceptorsOrder.PRE_AUTHORIZE.order - 1 }
    }

    override fun supportsAsyncExecution() = false

    override fun onApplicationEvent(event: AuthorizationDeniedEvent<*>) {
        val decision = Decision.current.get() ?: return
        when (val subject = event.`object`) {
            is MethodInvocation -> decision.record(subject, event.authorizationResult, DenialPhase.BEFORE_INVOCATION)
            is MethodInvocationResult -> decision.record(subject.methodInvocation, event.authorizationResult, DenialPhase.AFTER_INVOCATION)
        }
    }
}

/** Keep the Spring Security dependency optional for applications that use only the service catalog. */
internal object SpringAuthorization {
    private val present = ClassUtils.isPresent(
        "org.springframework.security.authorization.AuthorizationDeniedException", javaClass.classLoader,
    )

    fun allows(check: () -> Boolean): Boolean = try {
        check()
    } catch (ex: RuntimeException) {
        if (present && Decision.isDenial(ex)) false else throw ex
    }

    fun invoke(bean: Any, method: Method, args: Array<out Any?>, release: (Any?) -> Reply): Reply {
        fun invokeProxy() = try {
            method.invoke(bean, *args)
        } catch (ex: InvocationTargetException) {
            throw ex.targetException
        }
        return if (present) Decision(bean, method).invoke(::invokeProxy, release) else release(invokeProxy())
    }
}

/** An inner service may throw the same exception as an outer pre-check, even after a write. */
private class Decision(private val bean: Any, private val method: Method) {
    companion object {
        val current = ThreadLocal<Decision>()
        fun isDenial(ex: RuntimeException) = ex is AccessDeniedException || ex is AuthenticationCredentialsNotFoundException
    }

    private var invocation: MethodInvocation? = null
    private var evidence: AuthorizationResult? = null
    private var phase = DenialPhase.UNKNOWN
    private var ambiguous = false

    fun observe(call: MethodInvocation) {
        if (call !is ProxyMethodInvocation || call.proxy !== bean || call.method.name != method.name ||
            !call.method.parameterTypes.contentEquals(method.parameterTypes)) return
        if (invocation != null) ambiguous = true
        invocation = call
    }

    fun record(call: MethodInvocation, result: AuthorizationResult, timing: DenialPhase) {
        if (invocation !== call) return
        if (evidence != null) ambiguous = true
        evidence = result
        phase = timing
    }

    fun invoke(call: () -> Any?, release: (Any?) -> Reply): Reply {
        val previous = current.get()
        current.set(this)
        val value = try {
            call()
        } catch (ex: RuntimeException) {
            if (!isDenial(ex)) throw ex
            val matched = !ambiguous && evidence != null &&
                ex is AuthorizationDeniedException && evidence === ex.authorizationResult
            return Reply.AuthorizationDenied(if (matched) phase else DenialPhase.UNKNOWN)
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
        // A Spring denial handler may supply a replacement. It cannot turn a refused write into a success.
        if (evidence != null) return Reply.AuthorizationDenied(if (ambiguous) DenialPhase.UNKNOWN else phase)
        return release(value)
    }
}
