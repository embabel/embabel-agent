package com.embabel.agent.codemode.prototype.services.aop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.support.TransactionSynchronizationManager as Transactions
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Local control for the imperative Spring host. No remote worker or R2DBC is involved. */
class ContextBoundaryTest {
    @Test
    fun compareContextAcrossHops() = onVirtualThread {
        val db = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()
        val jdbc = JdbcTemplate(db)
        val owner = Thread.currentThread()
        val token = UsernamePasswordAuthenticationToken.authenticated("agent-alex", null, emptyList())
        val scheduler = Schedulers.newBoundedElastic(1, 1, "reactor-probe")
        fun rows() = jdbc.queryForObject("select count(*) from marker", Int::class.javaObjectType)
        try {
            jdbc.execute("create table marker(id int primary key)")
            SecurityContextHolder.getContext().authentication = token
            MDC.put("testTenant", "tenant-blue")
            TransactionTemplate(JdbcTransactionManager(db)).executeWithoutResult { tx ->
                jdbc.update("insert into marker values(1)")
                val holder = requireNotNull(Transactions.getResource(db))
                fun observe(label: String, same: Boolean) {
                    val current = Thread.currentThread()
                    val user = SecurityContextHolder.getContext().authentication
                    val tenant = MDC.get("testTenant")
                    val resource = Transactions.getResource(db)
                    val visible = rows()
                    println("$label virtual=${current.isVirtual} sameThread=${current === owner} " +
                        "sameJdbc=${resource === holder} rows=$visible user=${user?.name} mdc=$tenant")
                    check((current === owner) == same)
                    check(Transactions.isActualTransactionActive() == same)
                    check(if (same) resource === holder else resource == null)
                    check(if (same) user === token else user == null)
                    check(tenant == if (same) "tenant-blue" else null)
                    check(visible == if (same) 1 else 0)
                }
                observe("caller", true)
                onVirtualThread { observe("fresh-virtual", false) }
                runBlocking {
                    delay(1)
                    observe("runBlocking-resumed", true)
                    withContext(Dispatchers.Default) { observe("Dispatchers.Default", false) }
                    observe("runBlocking-returned", true)
                }
                val result = ReactiveSecurityContextHolder.getContext()
                    .publishOn(scheduler)
                    .transformDeferredContextual { source, context ->
                        source.map { security ->
                            observe("reactor-publishOn", false)
                            val tenant = context.get<String>("testTenant")
                            println("subscriber user=${security.authentication?.name} tenant=$tenant")
                            check(security.authentication === token && tenant == "tenant-blue")
                            true
                        }
                    }
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(token))
                    .contextWrite { it.put("testTenant", "tenant-blue") }
                    .block(Duration.ofSeconds(5))
                check(result == true)
                observe("caller-returned", true)
                tx.setRollbackOnly()
            }
            check(rows() == 0)
            println("after-rollback rows=0")
        } finally {
            SecurityContextHolder.clearContext()
            MDC.remove("testTenant")
            scheduler.dispose()
            db.shutdown()
        }
    }

    private fun onVirtualThread(block: () -> Unit) {
        val task = FutureTask<Unit> { block() }
        val thread = Thread.ofVirtual().inheritInheritableThreadLocals(false).start(task)
        try {
            task.get(15, TimeUnit.SECONDS)
        } finally {
            if (!task.isDone) thread.interrupt()
        }
    }
}
