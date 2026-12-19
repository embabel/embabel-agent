package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.ServiceCall
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spring.TransactionalServiceSandbox
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.domain.io.UserInput
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.nio.file.Path

data class Payout(val cents: Int, val eastPercent: Int)
data class Split(val east: Int, val west: Int)

@Service
class PayoutLedger(private val jdbc: JdbcTemplate) {
    var failAfterEast = false

    @CodeModeRead("Balance available in the pool, in cents", maxCalls = 1)
    fun available(): Int = jdbc.queryForObject("select cents from ledger where account = 'pool'", Int::class.javaObjectType)!!

    @CodeModeWrite("Add signed cents to pool, east or west. Returns the account's new balance", maxCalls = 3)
    fun post(account: String, delta: Int): Int {
        check(TransactionSynchronizationManager.isActualTransactionActive())
        check(jdbc.update("update ledger set cents = cents + ? where account = ?", delta, account) == 1)
        check(!failAfterEast || account != "east") { "Failure after second SQL update" }
        return jdbc.queryForObject("select cents from ledger where account = ?", Int::class.javaObjectType, account)!!
    }
}

@Agent(description = "Draft a reusable payout program")
internal class PayoutAuthor(private val environment: ServiceEnvironment<Payout, Split>) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Produce the payout program")
    fun draft(task: UserInput, context: OperationContext): Program {
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        return ServicePrograms(context).write(environment, task.content)
    }
}

class SplitPayoutTest {
    @Test fun `a retained program can make zero two or three postings and a failed debit pair rolls back`() =
        exercise(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SCENARIO_AUTHOR", matches = ".+")
    fun `one fresh model draft allocates unseen payouts on separate remote workers`(@TempDir directory: Path) =
        exercise(directory)

    private fun exercise(directory: Path?) {
        val proof = ScenarioProof("payout", directory)
        val db = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()
        try {
            val jdbc = JdbcTemplate(db)
            val ledger = PayoutLedger(jdbc)
            val catalog = ServiceCatalog.of(proof.proxy(ledger)).allowWrite(PayoutLedger::post) {
                val delta = it.path("delta").asInt()
                when (it.path("account").asString()) {
                    "pool" -> delta in -1000..-1
                    "east", "west" -> delta in 1..1000
                    else -> false
                }
            }
            val env = ServiceEnvironment(catalog, Payout::class.java, Split::class.java).withAssessment(::assess)
            val saved = proof.action(PayoutAuthor(env), UserInput(
                "Read the available balance once. If there are too few cents return zero for both shares without posting. " +
                    "Otherwise round cents times eastPercent / 100 to the nearest cent, ties up. West gets the remainder. " +
                    "Debit pool for the full amount, then credit east then west, skipping zero credits. Return each share. " +
                    "Inputs are positive cents up to 1000 and an integer percentage from 0 to 100."
            ), Program::class.java)
            val sandbox = TransactionalServiceSandbox(proof.provider, JdbcTransactionManager(db))
            jdbc.execute("create table ledger(account varchar primary key, cents int check (cents >= 0))")
            fun run(request: Payout, expected: Split?, pool: Int, posts: Int) {
                jdbc.update("delete from ledger")
                jdbc.update("insert into ledger values ('pool', 800), ('east', 0), ('west', 0)")
                ledger.failAfterEast = expected == null
                val result = sandbox.run(env, saved, request)
                val balances = jdbc.queryForList("select cents from ledger order by account", Int::class.javaObjectType)
                proof.record("$request balances=$balances", result, saved)
                assertEquals(if (expected == null) Status.FAILED else Status.ACCEPTED, result.status)
                assertEquals(expected, result.value)
                assertEquals(posts, result.receipts.count { it.writeMayHaveRun })
                assertEquals(listOf(expected?.east ?: 0, pool, expected?.west ?: 0), balances)
            }
            run(Payout(537, 50), Split(269, 268), 263, 3)
            run(Payout(901, 70), Split(0, 0), 800, 0)
            run(Payout(101, 0), Split(0, 101), 699, 2)
            run(Payout(537, 50), null, 800, 2)
            proof.finish(saved, "537")
        } finally {
            db.shutdown()
        }
    }

    private fun assess(request: Payout, result: Split, calls: List<ServiceCall>): Assessment<Split> {
        if (calls.firstOrNull()?.operation != "payoutLedger.available") return Assessment.Rejected("Missing balance")
        val funded = request.cents <= calls.first().value.asInt()
        val total = if (funded) request.cents else 0
        val east = (total * request.eastPercent + 50) / 100
        val expected = Split(east, total - east)
        val postings = listOf("pool" to -total, "east" to east, "west" to expected.west).filter { it.second != 0 }
        val actual = calls.drop(1).map { it.arguments.path("account").asString() to it.arguments.path("delta").asInt() }
        return if (result == expected && actual == postings) Assessment.Supported(result)
        else Assessment.Rejected("Unbalanced payout or incorrect rounding")
    }
}
