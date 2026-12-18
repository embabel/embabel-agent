package com.embabel.agent.codemode.prototype.g.spring

import com.embabel.agent.codemode.prototype.f.api.CallbackThread
import com.embabel.agent.codemode.prototype.f.api.Control
import com.embabel.agent.codemode.prototype.f.api.Outcome
import com.embabel.agent.codemode.prototype.f.api.Program
import com.embabel.agent.codemode.prototype.f.api.Status
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.g.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.g.api.ServiceSandbox
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

/** Default execution stays unwrapped. Selecting transactional() changes only the execution phase. */
open class SpringServiceSandbox(
    provider: SandboxProvider,
    manager: PlatformTransactionManager,
    vararg required: Control,
) : ServiceSandbox(provider, CallbackThread.CALLER, *required) {
    private val atomic by lazy { TransactionalServiceSandbox(provider, manager, *required) }
    private val outside = TransactionTemplate(manager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_NOT_SUPPORTED
    }

    internal override fun transactional(): ServiceSandbox = atomic

    internal final override fun author(draft: () -> Program): Program = checkNotNull(outside.execute {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "Cannot author a program inside an active Spring transaction"
        }
        draft()
    })
}

/**
 * Only an accepted program may commit. The transaction covers synchronous host callbacks
 * and assessment. Authoring precedes run. An existing REQUIRED transaction keeps final say.
 */
class TransactionalServiceSandbox(
    provider: SandboxProvider,
    manager: PlatformTransactionManager,
    vararg required: Control,
) : SpringServiceSandbox(provider, manager, *required) {
    internal override fun transactional(): ServiceSandbox = this

    private val transactions = TransactionTemplate(manager).apply { name = "code-mode" }

    override fun <I : Any, O : Any> run(
        environment: ServiceEnvironment<I, O>,
        program: Program,
        input: I,
    ): Outcome<O> = checkNotNull(transactions.execute { tx ->
        val outcome = super.run(environment, program, input)
        if (outcome.status == Status.ACCEPTED && !tx.isRollbackOnly) return@execute outcome

        // Failed attempts often return normally. Never publish a value backed by rolled-back writes.
        tx.setRollbackOnly()
        if (outcome.value == null) outcome else Outcome(
            Status.REJECTED, outcome.program, null,
            outcome.gaps + "Transaction marked for rollback", outcome.receipts,
        )
    })
}
