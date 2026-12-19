package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.CodeModeWrite
import com.embabel.agent.codemode.prototype.services.spring.CodeModeMethodSecurity
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.slf4j.MDC
import org.springframework.context.annotation.*
import org.springframework.core.annotation.Order
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.core.context.SecurityContext
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager as Transactions
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

data class Renewal(val customerId: String)

@Service
class SecuredPricing(private val jdbc: JdbcTemplate, private val trace: CallTrace) {
    @CodeModeRead("Fixed renewal discount in cents")
    fun amountCents() = 1_000

    @CodeModeWrite("Apply the fixed discount once to this customer and return the amount in cents")
    @PreAuthorize("hasAuthority('renewal:apply')")
    @Transactional
    fun applyDiscount(customerId: String): Int {
        trace.record("body")
        Transactions.registerSynchronization(object : TransactionSynchronization {
            override fun afterCompletion(status: Int) {
                trace.record(when (status) {
                    TransactionSynchronization.STATUS_COMMITTED -> "commit"
                    TransactionSynchronization.STATUS_ROLLED_BACK -> "rollback"
                    else -> "unknown"
                })
            }
        })
        val amount = amountCents()
        check(jdbc.update("insert into discount(customer_id, cents) values (?, ?)", customerId, amount) == 1)
        trace.record("insert")
        trace.afterInsert()
        if (trace.failAfterInsert) throw IllegalStateException("Synthetic failure after SQL insert")
        return amount
    }
}

/** Outside method security and transaction advice so that refused calls are also observable. */
@Aspect
@Order(0)
class DiscountAudit(private val trace: CallTrace) {
    @Around("execution(* com.embabel.agent.codemode.prototype.services.aop.SecuredPricing.applyDiscount(..))")
    fun audit(invocation: ProceedingJoinPoint): Any? {
        trace.record("aspect-in", proxy = invocation.getThis())
        try {
            return invocation.proceed().also { trace.record("aspect-out") }
        } catch (error: Throwable) {
            trace.record("aspect-error", error = error)
            throw error
        }
    }
}

class CallTrace(private val dataSource: DataSource) {
    data class Event(
        val phase: String, val thread: Thread, val principal: String?, val tenant: String?,
        val transaction: String?, val resource: Any?, val proxy: Any?, val error: Throwable?,
        val security: SecurityContext, val authentication: Any?,
    )
    val events = CopyOnWriteArrayList<Event>()
    @Volatile var failAfterInsert = false
    @Volatile var afterInsert: () -> Unit = {}

    fun record(phase: String, proxy: Any? = null, error: Throwable? = null) {
        events += Event(phase, Thread.currentThread(), SecurityContextHolder.getContext().authentication?.name,
            MDC.get("testTenant"), Transactions.getCurrentTransactionName().takeIf { Transactions.isActualTransactionActive() },
            Transactions.getResource(dataSource), proxy, error,
            SecurityContextHolder.getContext(), SecurityContextHolder.getContext().authentication)
    }
}

@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity(proxyTargetClass = true)
@EnableAspectJAutoProxy(proxyTargetClass = true)
@EnableTransactionManagement(proxyTargetClass = true)
@Import(CodeModeMethodSecurity::class, SecuredPricing::class, DiscountAudit::class, CallTrace::class)
class PricingConfig {
    @Bean(destroyMethod = "shutdown")
    fun dataSource() = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()

    @Bean fun transactions(dataSource: DataSource) = JdbcTransactionManager(dataSource)

    @Bean fun jdbc(dataSource: DataSource) = JdbcTemplate(dataSource).apply {
        execute("create table discount(customer_id varchar primary key, cents int not null)")
        execute("create table caller_marker(id int primary key)")
    }
}
