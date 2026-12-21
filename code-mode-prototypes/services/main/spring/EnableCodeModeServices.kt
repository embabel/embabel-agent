package com.embabel.agent.codemode.prototype.services.spring

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.services.api.ActionCatalog
import com.embabel.agent.codemode.prototype.services.api.AgentCatalog
import com.embabel.agent.codemode.prototype.services.api.ProgrammingEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.spi.DefaultServiceRuntime
import com.embabel.agent.spi.codemode.CodeModeProvider
import com.embabel.agent.spi.codemode.CodeModeRequest
import org.springframework.aop.scope.ScopedProxyFactoryBean
import org.springframework.aop.scope.ScopedProxyUtils
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.BeanFactoryUtils
import org.springframework.beans.factory.FactoryBean
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.context.annotation.Import
import org.springframework.util.ClassUtils
import java.util.ServiceLoader

/**
 * Opt in to all annotated reads in this Spring context as the default for code mode.
 * Supply a ServiceSandbox bean or install one default provider. An agent, Action or invocation can narrow this default.
 * Use an explicit ProgrammingEnvironment for caller-specific catalogs or write grants.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
@Import(ScannedCodeModeProvider::class)
annotation class EnableCodeModeServices

internal class ScannedCodeModeProvider(
    private val beans: ConfigurableListableBeanFactory,
) : CodeModeProvider, SmartInitializingSingleton {
    @Volatile private var environment: ProgrammingEnvironment? = null

    // Validate once at startup so an invalid read fails refresh. Retain only managed singletons or scoped proxies.
    override fun afterSingletonsInstantiated() {
        val services = beans.getBeanNamesForType(Any::class.java, true, false).filter(::annotated).map { name ->
            // withServices matches receivers by identity, so a fresh or scope-bound instance could never be selected.
            require(beans.isSingleton(name)) {
                "Code mode service bean '$name' is not a singleton. Use a scoped proxy " +
                    "(proxyMode = ScopedProxyMode.TARGET_CLASS or INTERFACES) or an explicit ProgrammingEnvironment"
            }
            beans.getBean(name)
        }
        val catalog = ServiceCatalog.of(*services.toTypedArray()).readOnly()
        fun present(type: Class<*>) =
            BeanFactoryUtils.beanNamesForTypeIncludingAncestors(beans, type, true, true).isNotEmpty()
        // Failed, ambiguous and unavailable explicit beans are configuration errors.
        val sandbox = when {
            present(ServiceSandbox::class.java) -> beans.getBean(ServiceSandbox::class.java)
            present(SandboxProvider::class.java) -> ServiceSandbox(beans.getBean(SandboxProvider::class.java))
            else -> {
                val defaults = ServiceLoader.load(DefaultServiceRuntime::class.java, beans.beanClassLoader).toList()
                check(defaults.size == 1) { "Configure a ServiceSandbox or install exactly one default service runtime" }
                defaults.single().sandbox()
            }
        }
        environment = ProgrammingEnvironment(sandbox) { catalog }
    }

    override fun invocation(request: CodeModeRequest) =
        checkNotNull(environment) { "Code mode services are not initialized" }.invocation(request).withAllApproved()

    /** Inspect definitions without creating unrelated beans. Keep the scoped proxy as the receiver. */
    private fun annotated(name: String): Boolean {
        if (ScopedProxyUtils.isScopedTarget(name)) return false
        val type = when (val instance = beans.getSingleton(name)) {
            is ScopedProxyFactoryBean -> beans.getType(ScopedProxyUtils.getTargetBeanName(name), false)
            null, is FactoryBean<*> -> beans.getType(name, false)
            else -> AopUtils.getTargetClass(instance)
        } ?: return false
        val userType = ClassUtils.getUserClass(type)
        // Exact declaring class or interfaces only; inherited superclass reads are never granted silently.
        return userType != ActionCatalog::class.java && userType != AgentCatalog::class.java &&
            (hasReads(userType) || ClassUtils.getAllInterfacesForClass(userType).any(::hasReads))
    }

    private fun hasReads(type: Class<*>): Boolean = type.declaredMethods.any {
        !it.isSynthetic && !it.isBridge && it.isAnnotationPresent(CodeModeRead::class.java)
    }
}
