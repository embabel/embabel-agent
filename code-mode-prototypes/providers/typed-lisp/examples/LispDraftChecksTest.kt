package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.lisp.TypedLisp
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LispDraftChecksTest {
    @Test fun serviceCompletionsAndTypedDiagnostics() {
        val stock = CheckedStock()
        val env = ServiceEnvironment(ServiceCatalog.of(stock), Unit::class.java, Int::class.java).withLanguage(TypedLisp)
        val client = DraftClient(env.withLanguage(LispLanguage).languageServices, "lisp")
        client.initialize()
        val prefix = "(checkedStock/av"
        client.open(prefix)
        assertEquals("(checkedStock/available checkedStock sku)", client.complete(0, prefix.length).at("/0/label").stringValue())
        client.change("(let<- [n (checkedStock/available checkedStock 3)] n)", 2)
        assertEquals(1, client.diagnostics().required("items").size())
        client.change("""(let<- [n (checkedStock/available checkedStock "TEA")] n)""", 3)
        assertTrue(client.diagnostics().required("items").isEmpty)
        assertEquals(0, stock.reads)
    }

    @Test fun repairSyntaxAndArgumentTypesBeforeInterpreting() {
        val good = """(let<- [n (checkedStock/available checkedStock "TEA")] n)"""
        for (bad in listOf(good.dropLast(1), good.replace("\"TEA\"", "3"))) {
            DraftRun(LispLanguage, TypedLisp).verifyCorrection(bad, good)
        }
    }
}
