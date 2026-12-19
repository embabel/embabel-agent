package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.ServiceCall
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import org.springframework.stereotype.Service

data class WalkLimit(val maxMinutes: Int)
data class Venue(val id: String, val minutes: Int)
data class VisitPlan(val stepFree: List<String>, val unverified: List<String>)

@Service
class VenueService {
    @CodeModeRead("Nearby venues with walking time in minutes, in no particular order", maxCalls = 1)
    fun nearby() = listOf(Venue("V52", 12), Venue("V16", 7), Venue("V23", 4), Venue("V99", 18), Venue("V31", 8))
}

@Service
class AccessService(private val checkEntrance: () -> String) {
    @CodeModeRead("Step-free entrance for this venue. YES means confirmed, NO means inaccessible, UNKNOWN means unverified")
    fun stepFree(id: String): String = when (id) {
        "V23", "V52" -> "YES"
        "V16" -> "NO"
        "V31" -> checkEntrance()
        else -> error("Unexpected lookup for $id")
    }
}

internal fun tripEnvironment(venues: VenueService, access: AccessService) =
    ServiceEnvironment(ServiceCatalog.of(venues, access), WalkLimit::class.java, VisitPlan::class.java)
        .withAssessment(::assessVisits)

/** Distinguish missing evidence from an explicit UNKNOWN answer to a completed lookup. */
private fun assessVisits(limit: WalkLimit, plan: VisitPlan, calls: List<ServiceCall>): Assessment<VisitPlan> {
    val venues = calls.singleOrNull { it.operation == "venueService.nearby" }?.value
        ?: return Assessment.Rejected("No venue list")
    val required = venues.filter { it.path("minutes").asInt() <= limit.maxMinutes }
        .sortedBy { it.path("minutes").asInt() }.map { it.path("id").asString() }
    val checks = calls.filter { it.operation == "accessService.stepFree" }
    val answers = checks.associate { it.arguments.path("id").asString() to it.value.asString() }
    if (checks.size != required.size || answers.keys != required.toSet() || answers.size != required.size)
        return Assessment.Rejected("Expected one lookup per in-range venue")
    if (answers.values.any { it !in setOf("YES", "NO", "UNKNOWN") })
        return Assessment.Rejected("Unrecognized entrance status")
    val confirmed = required.filter { answers[it] == "YES" }
    val pending = required.filter { answers[it] == "UNKNOWN" }
    if (plan != VisitPlan(confirmed, pending)) return Assessment.Rejected("Plan contradicts entrance checks")
    return Assessment.Supported(plan, pending.map { "Unverified entrance at $it" })
}
