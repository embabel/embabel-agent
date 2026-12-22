package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.SourceCheck
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JavaScriptArgumentsTest {
    class SalesReports {
        @CodeModeRead fun sql(statement: String, region: String, minimum: Int): Int = error("No reads during checks")
        @CodeModeRead fun price(active: Boolean, price: Double): Int = error("No reads during checks")
        fun hidden() = 0
    }

    private val services = ServiceEnvironment(ServiceCatalog.of(SalesReports()), String::class.java, Int::class.java)
        .withLanguage(ParsedJavaScript).languageServices

    private fun checkBody(body: String) = services.check("function main(input) {\r\n$body\r\n}")
    private fun rejected(body: String) = assertInstanceOf(SourceCheck.Rejected::class.java, checkBody(body))
    private fun accepted(body: String) = assertInstanceOf(SourceCheck.Passed::class.java, checkBody(body))

    @Test fun locateTheWrongLiteralEvenWhenAnotherArgumentIsUnknown() {
        val line = """  return salesReports.sql(q, "west", "invalid");"""
        val issue = rejected(line)
        assertEquals("salesReports.sql: argument 3 (minimum) expects integer, got string", issue.message)
        assertEquals(2, issue.line)
        assertEquals(line.indexOf("\"invalid\"") + 1, issue.column)
    }

    @Test fun checkTheSignedWireRangeAndPrimitiveTypes() {
        fun sql(value: String) = """return salesReports.sql(q, "west", $value);"""
        for (literal in listOf("-2147483648", "2147483647", "1.0", "2e3", "(+4)")) accepted(sql(literal))
        for (literal in listOf("-2147483649", "2147483648", "-0.1", "null", "true", "[]", "({})")) {
            assertTrue("expects integer" in rejected(sql(literal)).message)
        }
        accepted("return salesReports.price(true, 10);")
        accepted("return salesReports.price(false, -0.5);")
        assertTrue("expects boolean" in rejected("return salesReports.price(1, 10);").message)
        assertTrue("expects number" in rejected("return salesReports.price(true, '1');").message)
        assertTrue("expects string" in rejected("return salesReports.sql(q, false, 42);").message)
    }

    @Test fun checkOnlyMethodsOnTheSelectedReceiver() {
        assertTrue("salesReports.hidden" in rejected("return salesReports.hidden();").message)
        assertTrue("expects 3 arguments" in rejected("return salesReports.sql(input);").message)
        rejected("return salesReports.sql(q, 'west', 1, 2);")
        accepted("return input.hidden();")
        accepted("return salesReports.sql(q, 'west', input);")
        accepted("return salesReports.sql(q, 'west', getMinimum());")
        accepted("return salesReports[input](1);")
    }

    @Test fun localBindingsCanShadowTheService() {
        accepted("var salesReports = input; return salesReports.hidden();")
        accepted("function f(salesReports) { return salesReports.hidden(); } return f(input);")
        accepted("function f() { return salesReports.hidden(); } var salesReports = input; return f();")
        accepted("try { return 1; } catch (salesReports) { return salesReports.hidden(); }")
        rejected("function f(salesReports) { return salesReports.hidden(); } return salesReports.hidden();")
    }
}
