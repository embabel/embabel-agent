package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.common.createObject
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.spring.EnableCodeModeServices
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.domain.io.UserInput
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.service.AiServices
import org.springframework.ai.chat.client.ChatClient
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Service

@Configuration(proxyBeanMethods = false)
@EnableCodeModeServices
class QueueConfiguration {
    @Bean
    fun sandbox(provider: SandboxProvider) = ServiceSandbox(provider)
}

@Agent(description = "Find the next step for each qualifying account")
class ClassicQueue(
    private val sales: SalesReports,
    private val incidents: IncidentDesk,
    private val support: SupportTeam,
    private val offers: OfferDesk,
) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return a customer follow-up report")
    fun review(request: UserInput, context: OperationContext): FollowUpReport =
        context.ai().withDefaultLlm()
            .withToolObjects(sales, incidents, support, offers)
            .createObject<FollowUpReport>(request.content)
}

@Service
class SpringQueue(
    private val client: ChatClient,
    private val sales: SalesReports,
    private val incidents: IncidentDesk,
    private val support: SupportTeam,
    private val offers: OfferDesk,
) {
    fun review(question: String): FollowUpReport =
        requireNotNull(client.prompt().user(question)
            .tools(sales, incidents, support, offers)
            .call().entity(FollowUpReport::class.java))
}

interface QueueAssistant {
    fun review(question: String): FollowUpReport
}

@Configuration(proxyBeanMethods = false)
class LangChainQueue {
    @Bean
    fun assistant(
        model: ChatModel,
        sales: SalesReports,
        incidents: IncidentDesk,
        support: SupportTeam,
        offers: OfferDesk,
    ): QueueAssistant = AiServices.builder(QueueAssistant::class.java)
        .chatModel(model)
        .tools(sales, incidents, support, offers)
        .build()
}

enum class QueueJob {
    OUTREACH,
    REFUNDS,
}

@Agent(description = "Find the next step for each qualifying account")
class FixedQueue(
    private val sales: SalesReports,
    private val incidents: IncidentDesk,
    private val support: SupportTeam,
    private val offers: OfferDesk,
) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return a customer follow-up report")
    fun review(request: QueueJob): FollowUpReport = when (request) {
        QueueJob.OUTREACH -> outreach()
        QueueJob.REFUNDS -> refunds()
    }

    private fun outreach(): FollowUpReport {
        val query = """
            WITH net AS (
                SELECT o.customer_id, o.id,
                    (SELECT SUM(cents) FROM lines WHERE order_id = o.id) -
                    COALESCE((SELECT SUM(cents) FROM refunds WHERE order_id = o.id), 0) AS amount
                FROM orders o WHERE o.state = 'PAID'
            )
            SELECT c.id AS customer, SUM(net.amount) AS score
            FROM customers c JOIN net ON net.customer_id = c.id
            WHERE c.region = :region
            GROUP BY c.id HAVING SUM(net.amount) >= :minimum
            ORDER BY score DESC, customer ASC LIMIT 10
        """.trimIndent()
        return FollowUpReport(sales.sql(query, "west", 600).map { (customer, score) ->
            val route = if (score >= 900 && incidents.active(customer)) support.owner(customer)
                else offers.quote(customer)
            FollowUp(customer, score, route)
        })
    }

    private fun refunds(): FollowUpReport {
        val query = """
            SELECT c.id AS customer, SUM(r.cents) AS score
            FROM customers c JOIN orders o ON c.id = o.customer_id
            JOIN refunds r ON r.order_id = o.id
            WHERE c.region = :region AND o.state = 'PAID'
            GROUP BY c.id HAVING SUM(r.cents) >= :minimum
            ORDER BY score DESC, customer ASC LIMIT 10
        """.trimIndent()
        return FollowUpReport(sales.sql(query, "west", 100)
            .filter { incidents.active(it.customer) }
            .map { FollowUp(it.customer, it.score, support.owner(it.customer)) })
    }
}
