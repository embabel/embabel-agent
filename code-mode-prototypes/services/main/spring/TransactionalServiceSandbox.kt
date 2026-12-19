package com.embabel.agent.codemode.prototype.services.spring

import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.CallbackThread
import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

/** Default execution stays unwrapped. Selecting transactional() changes only the execution phase. */
open class SpringServiceSandbox(
    provider: SandboxProvider,
    manager: PlatformTransactionManager,
    policy: SandboxPolicy,
    vararg required: Control,
) : ServiceSandbox(provider, CallbackThread.CALLER, policy, *required) {
    constructor(provider: SandboxProvider, manager: PlatformTransactionManager, vararg required: Control) :
        this(provider, manager, SandboxPolicy(), *required)

    private val controls = required.copyOf()
    private val atomic by lazy { TransactionalServiceSandbox(provider, manager, policy, *controls) }
    private val outside = TransactionTemplate(manager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_NOT_SUPPORTED
    }

    internal override fun transactional(): ServiceSandbox = atomic

    internal final override fun writeRefusal(): String? =
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            "The current Spring transaction is read-only"
        else null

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
    policy: SandboxPolicy,
    vararg required: Control,
) : SpringServiceSandbox(provider, manager, policy, *required) {
    constructor(provider: SandboxProvider, manager: PlatformTransactionManager, vararg required: Control) :
        this(provider, manager, SandboxPolicy(), *required)

    internal override fun transactional(): ServiceSandbox = this

    private val transactions = TransactionTemplate(manager).apply { name = "code-mode" }

    override fun <I : Any, O : Any> run(
        environment: ServiceEnvironment<I, O>,
        program: Program,
        input: I,
    ): Outcome<O> {
        var observed: Outcome<O>? = null
        return try {
            checkNotNull(transactions.execute { tx ->
                val outcome = super.run(environment, program, input)
                observed = outcome
                if (outcome.status == Status.REFUSED) return@execute outcome
                if (outcome.status == Status.ACCEPTED && !tx.isRollbackOnly) return@execute outcome

                tx.setRollbackOnly()
                if (outcome.value == null) outcome else Outcome(
                    Status.REJECTED, outcome.program, null,
                    outcome.gaps + "Transaction marked for rollback", outcome.receipts,
                )
            })
        } catch (failure: RuntimeException) {
            // A completion callback can fail on either side of the durable commit.
            val attempt = observed ?: throw failure
            Outcome(Status.INDETERMINATE, attempt.program, null,
                attempt.gaps + "Transaction completion failed", attempt.receipts)
        }
    }
}
