package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.sandbox.api.SandboxJson
import com.embabel.agent.codemode.prototype.services.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import tools.jackson.databind.JsonNode

internal class DraftClient(services: LanguageServices, private val languageId: String) {
    private val uri = "embabel:///draft"
    private val session = LanguageServerSession(services, uri, languageId)
    private val document = mapOf("textDocument" to mapOf("uri" to uri))
    private val json = SandboxJson.mapper

    fun request(method: String, params: Any? = null): JsonNode {
        val body = mapOf("jsonrpc" to "2.0", "method" to method, "id" to "test", "params" to params)
        val response = json.readTree(checkNotNull(session.handle(json.writeValueAsString(body))))
        assertEquals("test", response.required("id").stringValue())
        return response
    }

    fun send(method: String, params: Any? = null) {
        val body = mapOf("jsonrpc" to "2.0", "method" to method, "params" to params)
        assertNull(session.handle(json.writeValueAsString(body)))
    }

    fun initialize(): JsonNode {
        val result = request("initialize", mapOf("capabilities" to emptyMap<String, Any>()))
        send("initialized", emptyMap<String, Any>())
        return result.required("result").required("capabilities")
    }

    fun open(text: String, language: String = languageId) = send("textDocument/didOpen", mapOf(
        "textDocument" to mapOf("uri" to uri, "version" to 1, "languageId" to language, "text" to text),
    ))

    fun change(text: String, version: Int) = send("textDocument/didChange", mapOf(
        "textDocument" to mapOf("uri" to uri, "version" to version),
        "contentChanges" to listOf(mapOf("text" to text)),
    ))

    fun close() = send("textDocument/didClose", document)

    fun complete(line: Int, character: Int): JsonNode = request("textDocument/completion",
        document + ("position" to mapOf("line" to line, "character" to character))).required("result")

    fun diagnosticResponse() = request("textDocument/diagnostic", document)
    fun diagnostics(): JsonNode = diagnosticResponse().required("result")
}

class LanguageServerSessionTest {
    private val stock = CheckedStock()
    private val env = ServiceEnvironment(ServiceCatalog.of(stock), Unit::class.java, Int::class.java)
    private val services = env.withLanguage(ParsedJavaScript).languageServices
    private val client = DraftClient(services, "javascript")
    private val valid = """function main(input) { return checkedStock.available("TEA"); }"""

    @Test fun completionReplacesOnlyTheScopedPrefixAtTheUtf16Cursor() {
        val capabilities = client.initialize()
        assertEquals("utf-16", capabilities.required("positionEncoding").stringValue())
        assertEquals(1, capabilities.at("/textDocumentSync/change").intValue())
        val start = "/*🚀*/ return "
        val cursor = start.length + "checkedStock.av".length
        client.open("function main(input) {\r\n${start}checkedStock.avXYZ;\r\n}")
        val items = client.complete(1, cursor)
        assertEquals(1, items.size())
        assertEquals("checkedStock.available(sku)", items.at("/0/label").stringValue())
        assertEquals(start.length, items.at("/0/textEdit/range/start/character").intValue())
        assertEquals(cursor, items.at("/0/textEdit/range/end/character").intValue())
        assertTrue(client.complete(1, cursor + 3).isEmpty)
        client.change("checkedStock.hid", 2)
        assertTrue(client.complete(0, 16).isEmpty)
        assertEquals(0, stock.reads)
    }

    @Test fun diagnosticsFollowOnlyNewerFullTextAndNeverInvokeTheReceiver() {
        client.initialize()
        val invalid = "function main(input) {\n  var x = ;\n}"
        client.open(invalid)
        val report = client.diagnostics()
        assertEquals("full", report.required("kind").stringValue())
        val issue = report.at("/items/0")
        assertEquals(1, issue.required("severity").intValue())
        assertEquals(1, issue.at("/range/start/line").intValue())
        assertTrue(issue.required("message").stringValue().isNotBlank())
        client.change(valid, 3)
        client.change(invalid, 2)
        assertTrue(client.diagnostics().required("items").isEmpty)
        client.close()
        assertEquals(-32602, client.diagnosticResponse().at("/error/code").intValue())
        assertEquals(0, stock.reads)
    }

    @Test fun protocolRestrictsLifecycleMethodsAndDocuments() {
        assertEquals(-32002, client.diagnosticResponse().at("/error/code").intValue())
        client.initialize()
        client.open(valid, "typescript")
        assertEquals(-32602, client.diagnosticResponse().at("/error/code").intValue())
        client.open(valid)
        val other = mapOf("textDocument" to mapOf("uri" to "file:///other.js"))
        assertEquals(-32602, client.request("textDocument/diagnostic", other).at("/error/code").intValue())
        assertEquals(-32601, client.request("workspace/executeCommand").at("/error/code").intValue())
        assertTrue(client.request("shutdown").required("result").isNull)
        assertEquals(-32600, client.diagnosticResponse().at("/error/code").intValue())
        client.send("exit")
        assertEquals(0, stock.reads)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TYPESCRIPT_HOME", matches = ".+")
    fun typeScriptUsesDraftCoordinatesAndNeverRunsTheEmittedProgram() {
        val ts = DraftClient(env.withLanguage(TypeScriptLanguage).languageServices, "typescript")
        ts.initialize()
        ts.open("return checkedStock.av")
        assertEquals("checkedStock.available(sku)", ts.complete(0, 22).at("/0/label").stringValue())
        ts.change("const id = 1;\nreturn checkedStock.available(id);", 2)
        val problem = ts.diagnostics().at("/items/0")
        assertTrue(problem.required("message").stringValue().contains("TS2345"))
        assertEquals(1, problem.at("/range/start/line").intValue())
        assertEquals("return checkedStock.available(".length, problem.at("/range/start/character").intValue())
        ts.change("""return checkedStock.available("TEA");""", 3)
        assertTrue(ts.diagnostics().required("items").isEmpty)
        assertEquals(0, stock.reads)
    }

    @Test fun anUnavailableCheckerCannotReturnACleanReport() {
        val unchecked = DraftClient(env.languageServices, "javascript")
        unchecked.initialize()
        unchecked.open(valid)
        assertEquals(-32803, unchecked.diagnosticResponse().at("/error/code").intValue())
        assertEquals(0, stock.reads)
    }
}
