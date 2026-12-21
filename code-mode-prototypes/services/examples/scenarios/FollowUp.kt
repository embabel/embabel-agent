package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.domain.io.UserInput
import dev.langchain4j.agent.tool.Tool as LangChainTool
import org.springframework.ai.tool.annotation.Tool
import org.springframework.stereotype.Service

data class FollowUp(val customer: String, val score: Int, val route: String)
data class FollowUpReport(val rows: List<FollowUp>)

@Agent(description = "Find the next step for each qualifying account")
class FollowUpAgent {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return a customer follow-up report")
    @CodeModeScope(SalesReports::class, IncidentDesk::class, SupportTeam::class, OfferDesk::class)
    fun review(request: UserInput, context: OperationContext): FollowUpReport =
        context.codeMode().createObject<FollowUpReport>(request.content)
}

@Service
class IncidentDesk(private val activeCustomers: Set<String>) {
    @CodeModeRead(ACTIVE_DESCRIPTION)
    @Tool(description = ACTIVE_DESCRIPTION)
    @LangChainTool(ACTIVE_DESCRIPTION)
    fun active(customer: String): Boolean = customer in activeCustomers
}

@Service
class SupportTeam(private val elapsedMinutes: Int = 29) {
    private data class Assignment(val team: String, val responseMinutes: Int, val acknowledged: Boolean)

    private val assignments = mapOf(
        "C17" to Assignment("team-violet", 30, false),
        "C24" to Assignment("team-amber", 60, true),
    )

    @CodeModeRead(OWNER_DESCRIPTION)
    @Tool(description = OWNER_DESCRIPTION)
    @LangChainTool(OWNER_DESCRIPTION)
    fun owner(customer: String): String {
        val assignment = assignments.getValue(customer)
        return if (!assignment.acknowledged && elapsedMinutes >= assignment.responseMinutes) "duty-manager"
            else assignment.team
    }
}

@Service
class OfferDesk {
    @CodeModeRead(QUOTE_DESCRIPTION)
    @Tool(description = QUOTE_DESCRIPTION)
    @LangChainTool(QUOTE_DESCRIPTION)
    fun quote(customer: String): String = mapOf(
        "C17" to "review-41", "C24" to "review-27", "C39" to "review-12",
    ).getValue(customer)
}

private const val ACTIVE_DESCRIPTION = "Whether this customer currently has an open incident"

private const val OWNER_DESCRIPTION = "Return the assigned support route for a customer with an open incident"

private const val QUOTE_DESCRIPTION = "Look up the current offer route for this customer without applying the offer"
