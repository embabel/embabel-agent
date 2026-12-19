package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.spring.CodeModeMethodSecurity
import org.aopalliance.intercept.MethodInvocation
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.authorization.AuthorizationEventPublisher
import org.springframework.security.authorization.AuthorizationResult
import org.springframework.security.authorization.SpringAuthorizationEventPublisher
import org.springframework.security.authorization.method.HandleAuthorizationDenied
import org.springframework.security.authorization.method.MethodAuthorizationDeniedHandler
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.stereotype.Service
import kotlin.reflect.KFunction

class MethodSecurityIntegrationTest {
    @Test
    fun `a Spring fallback cannot turn an observed denial into a successful write`() {
        AnnotationConfigApplicationContext(Observed::class.java).use { spring ->
            val bean = spring.getBean(Payments::class.java)
            assertEquals(1000, bean.masked())
            checkDenied(bean, Payments::masked, DenialPhase.BEFORE_INVOCATION)
            checkDenied(bean, Payments::charge, DenialPhase.BEFORE_INVOCATION)
        }
    }

    @Test
    fun `a custom publisher keeps control and an unobserved denial has unknown timing`() {
        AnnotationConfigApplicationContext(Custom::class.java).use { spring ->
            val custom = spring.getBean(Custom::class.java)
            checkDenied(spring.getBean(Payments::class.java), Payments::charge, DenialPhase.UNKNOWN)
            assertEquals(1, custom.published)
        }
    }

    @Test
    fun `a Spring proxy without the observer still yields a conservative denial`() {
        AnnotationConfigApplicationContext(Basic::class.java).use { spring ->
            checkDenied(spring.getBean(Payments::class.java), Payments::charge, DenialPhase.UNKNOWN)
        }
    }

    private fun checkDenied(bean: Payments, method: KFunction<Int>, phase: DenialPhase) {
        val catalog = ServiceCatalog.of(bean).allowWrite(method) { true }
        val env = ServiceEnvironment(catalog, Unit::class.java, Int::class.javaObjectType)
            .withAssessment { _, amount, _ -> Assessment.Supported(amount) }
        val program = env.program("function main(input) { return payments.${method.name}(); }")
        val result = ServiceSandbox(RhinoProvider()).run(env, program, Unit)
        assertEquals(Status.AUTHORIZATION_DENIED, result.status)
        assertEquals(phase, result.receipts.single().denialPhase)
        assertEquals(phase != DenialPhase.BEFORE_INVOCATION, result.writeMayHaveRun)
        assertNull(result.value)
    }

    @Service
    class Payments {
        @CodeModeWrite
        @PreAuthorize("denyAll()")
        fun charge(): Int = error("Must never enter charge")

        @CodeModeWrite
        @PreAuthorize("denyAll()")
        @HandleAuthorizationDenied(handlerClass = Replacement::class)
        fun masked(): Int = error("Must never enter masked")
    }

    class Replacement : MethodAuthorizationDeniedHandler {
        override fun handleDeniedInvocation(methodInvocation: MethodInvocation, authorizationResult: AuthorizationResult) = 1000
    }

    @Configuration(proxyBeanMethods = false)
    @EnableMethodSecurity(proxyTargetClass = true)
    @Import(Payments::class, Replacement::class)
    class Basic

    @Configuration(proxyBeanMethods = false)
    @Import(Basic::class, CodeModeMethodSecurity::class)
    class Observed

    @Configuration(proxyBeanMethods = false)
    @Import(Observed::class)
    class Custom {
        var published = 0
        @Bean fun applicationPublisher(): AuthorizationEventPublisher = SpringAuthorizationEventPublisher { published++ }
    }
}
