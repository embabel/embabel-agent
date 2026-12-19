package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.domain.io.UserInput
import org.springframework.stereotype.Service

data class FollowUp(val customer: String, val score: Int, val route: String)
data class FollowUpReport(val rows: List<FollowUp>)

@Agent(description = "Find the next step for each qualifying account")
class FollowUpAgent {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return a customer follow-up report")
    @CodeModeScope("salesReports.sql", "incidentDesk.active", "supportTeam.owner", "offerDesk.quote")
    fun review(request: UserInput, context: OperationContext): FollowUpReport =
        context.codeMode().createObject<FollowUpReport>(request.content)
}

@Service
class IncidentDesk(private val activeCustomers: Set<String>) {
    @CodeModeRead("Whether this customer currently has an open incident")
    fun active(customer: String): Boolean = customer in activeCustomers
}

@Service
class SupportTeam {
    @CodeModeRead("Return the assigned support route for a customer with an open incident")
    fun owner(customer: String): String = mapOf("C17" to "team-violet", "C24" to "team-amber").getValue(customer)
}

@Service
class OfferDesk {
    @CodeModeRead("Look up the current offer route for this customer without applying the offer")
    fun quote(customer: String): String = mapOf(
        "C17" to "review-41", "C24" to "review-27", "C39" to "review-12",
    ).getValue(customer)
}
