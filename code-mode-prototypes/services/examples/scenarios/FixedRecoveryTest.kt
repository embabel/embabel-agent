package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.junit.jupiter.api.Test

class FixedRecoveryTest {
    @Test
    fun fixedActionMatchesAllAnswers() {
        for (job in ChangeJob.entries) for (portfolio in Portfolio.entries) {
            ChangeFixture(portfolio).use { fixture ->
                val app = fixture.spring
                val action = app.autowireCapableBeanFactory.createBean(FixedRecovery::class.java)
                val agent = AgentMetadataReader().createAgentMetadata(action) as com.embabel.agent.core.Agent
                val platform = IntegrationTestUtils.dummyAgentPlatform(ScriptedLlmOperations(), app)
                val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to job))
                fixture.verify(job, process.run().resultOfType(FollowUpReport::class.java))
            }
        }
    }
}

@Agent(description = "Find replacements for customers with falling spending")
class FixedRecovery(private val accounts: Accounts, private val care: Care, private val stock: Stock) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return the requested customer replacement report")
    fun review(request: ChangeJob): FollowUpReport {
        val candidates = eligible(accounts.history(), care.blocked(), stock.options())
        return FollowUpReport(when (request) {
            ChangeJob.RECOVERY -> recovery(candidates)
            ChangeJob.REGIONAL -> regional(candidates)
            ChangeJob.CAPACITY -> capacity(candidates)
        })
    }
}

private data class Candidate(val customer: String, val region: String, val loss: Int, val options: List<Replacement>)

private fun eligible(
    history: List<Spending>,
    blocked: List<String>,
    stock: List<Replacement>
): List<Candidate> {
    return history
        .asSequence()
        .filter { spending -> spending.customer !in blocked }
        .mapNotNull { spending ->
            val mean = spending.prior.sum() / spending.prior.size
            val loss = mean - spending.current
            if (loss <= 0 || loss * 100 <= mean * 30) {
                null
            } else {
                val options = stock.filter { replacement ->
                    replacement.customer == spending.customer &&
                        replacement.units > 0 &&
                        replacement.margin >= 20 &&
                        replacement.days <= spending.deadline
                }
                if (options.isEmpty()) null
                else Candidate(spending.customer, spending.region, loss, options)
            }
        }
        .toList()
}

private fun recovery(candidates: List<Candidate>): List<FollowUp> {
    return candidates
        .mapNotNull { candidate ->
            val option = candidate.options
                .sortedWith(compareByDescending<Replacement> { it.margin }.thenBy { it.sku })
                .firstOrNull()

            option?.let { FollowUp(candidate.customer, candidate.loss, it.sku) }
        }
        .sortedWith(compareByDescending<FollowUp> { it.score }.thenBy { it.customer })
}

private fun regional(candidates: List<Candidate>): List<FollowUp> {
    return candidates
        .groupBy { candidate -> candidate.region }
        .map { (region, customers) ->
            val sortedLosses = customers.map { candidate -> candidate.loss }.sorted()
            val middle = sortedLosses.size / 2
            val median = if (sortedLosses.size % 2 == 0) {
                (sortedLosses[middle - 1].toLong() + sortedLosses[middle].toLong()) / 2.0
            } else {
                sortedLosses[middle].toDouble()
            }

            val selected = customers.minWith(
                compareBy<Candidate> { candidate ->
                    kotlin.math.abs(candidate.loss.toDouble() - median)
                }.thenBy { candidate -> candidate.customer }
            )
            val option = selected.options.sortedWith(
                compareByDescending<Replacement> { replacement -> replacement.margin }
                    .thenBy { replacement -> replacement.sku }
            ).first()

            FollowUp(selected.customer, selected.loss, option.sku)
        }
        .sortedBy { followUp -> candidates.first { candidate -> candidate.customer == followUp.customer }.region }
}

private fun capacity(candidates: List<Candidate>): List<FollowUp> {
    data class Choice(
        val first: Candidate,
        val firstOption: Replacement,
        val second: Candidate,
        val secondOption: Replacement
    )

    val choices = candidates
        .sortedBy { candidate -> candidate.customer }
        .flatMapIndexed { firstIndex, first ->
            candidates
                .filter { second -> second.customer > first.customer }
                .flatMap { second ->
                    if (first.region == second.region) {
                        emptyList()
                    } else {
                        first.options.flatMap { firstOption ->
                            second.options.mapNotNull { secondOption ->
                                if (firstOption.sku == secondOption.sku) {
                                    null
                                } else {
                                    Choice(first, firstOption, second, secondOption)
                                }
                            }
                        }
                    }
                }
        }

    val best = choices.sortedWith(
        compareByDescending<Choice> { choice -> choice.first.loss + choice.second.loss }
            .thenByDescending { choice -> choice.firstOption.margin + choice.secondOption.margin }
            .thenBy { choice -> choice.first.customer }
            .thenBy { choice -> choice.firstOption.sku }
            .thenBy { choice -> choice.second.customer }
            .thenBy { choice -> choice.secondOption.sku }
    ).firstOrNull() ?: return emptyList()

    return listOf(
        FollowUp(best.first.customer, best.first.loss, best.firstOption.sku),
        FollowUp(best.second.customer, best.second.loss, best.secondOption.sku)
    )
}
