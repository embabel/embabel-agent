package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.reference.LiteralText
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.fromFunction
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.module.kotlin.jacksonObjectMapper

data class CaseFile(val customerId: String, val product: String)
data class Diagnosis(val severity: String)

class Blackboard(private val context: OperationContext) {
    @CodeModeRead("Read the customerId and product for this investigation", maxCalls = 1)
    fun caseFile(): CaseFile = context["caseFile"] as? CaseFile ?: error("Missing case file")
}

/** The account, incident and runbook data in these views are synthetic. */
@Service
class Services {
    @CodeModeRead("Look up the account tier for the case file's customerId", maxCalls = 1)
    @Transactional(readOnly = true)
    fun accountTier(customerId: String): String {
        require(customerId == "C41")
        return "gold"
    }
}

class Tools {
    data class Lookup(val product: String)

    private val json = jacksonObjectMapper()
    private val lookup = Tool.fromFunction<Lookup, String>("lookupIncident", "Check incident status") {
        require(it.product == "relay")
        "degraded"
    }

    @CodeModeRead("Check the incident status for the case file's product", maxCalls = 1)
    fun incident(product: String): String {
        val reply = lookup.call(json.writeValueAsString(Lookup(product)))
        return (reply as? Tool.Result.Text)?.content ?: error("Incident lookup failed")
    }
}

class Knowledge {
    private val approved = listOf(LiteralText("relay", "Support runbook", "Route to support"))

    @CodeModeRead("Find the routing instruction in the approved product runbooks", maxCalls = 1)
    fun search(product: String): String = approved.single { it.name == product }.notes()
}

class Ai(private val context: OperationContext) {
    @CodeModeRead("Classify the status from tools.incident and return its severity", maxCalls = 1)
    fun classify(incident: String): String {
        require(incident in setOf("healthy", "degraded", "outage"))
        val runner = context.promptRunner()
        check(context.toolGroups.isEmpty() && runner.toolGroups.isEmpty() && runner.toolObjects.isEmpty()
            && runner.messages.isEmpty() && runner.images.isEmpty())
        return runner.createObject("Classify the severity of the incident status '$incident'.", Diagnosis::class.java).severity
    }
}
