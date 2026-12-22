package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.sandbox.api.SandboxJson
import com.embabel.agent.codemode.prototype.services.api.LanguageServices
import com.embabel.agent.codemode.prototype.services.api.SourceCheck
import tools.jackson.databind.JsonNode

/**
 * A synchronous LSP 3.17 subset for a single virtual draft. The host fixes the schema and language.
 * Pass one JSON-RPC body at a time in order. URIs are opaque keys, never paths to resolve.
 */
internal class LanguageServerSession(
    private val services: LanguageServices,
    private val uri: String,
    private val languageId: String,
) {
    private enum class State { NEW, STARTING, READY, SHUTDOWN, EXITED }
    private data class Document(val version: Int, val text: String?)
    private var state = State.NEW
    private var document: Document? = null

    fun handle(message: String): String? {
        if (state == State.EXITED) return null
        val rpc = SandboxJson.parse(message) ?: return error(null, -32700, "Parse error")
        val id = rpc.get("id")
        val method = rpc.path("method")
        if (!rpc.path("jsonrpc").isString || rpc.path("jsonrpc").stringValue() != "2.0" || !method.isString ||
            id != null && !id.isInt && !id.isString) return error(null, -32600, "Invalid request")
        val name = method.stringValue()
        val params = rpc.path("params")
        if (id == null) {
            notify(name, params)
            return null
        }
        fun result(value: Any?) = response(id, "result", value)
        if (state == State.NEW && name == "initialize") {
            state = State.STARTING
            return result(mapOf("capabilities" to mapOf(
                "positionEncoding" to "utf-16",
                "textDocumentSync" to mapOf("openClose" to true, "change" to 1),
                "completionProvider" to mapOf("triggerCharacters" to listOf(".", "/")),
                "diagnosticProvider" to mapOf("interFileDependencies" to false, "workspaceDiagnostics" to false),
            )))
        }
        if (state == State.SHUTDOWN || name == "initialize") return error(id, -32600, "Invalid request")
        if (state != State.READY) return error(id, -32002, "Server not initialized")
        if (name == "shutdown") {
            state = State.SHUTDOWN
            document = null
            return result(null)
        }
        if (name != "textDocument/completion" && name != "textDocument/diagnostic") {
            return error(id, -32601, "Method not found")
        }
        val text = document?.text
        if (text == null || params.at("/textDocument/uri").asString("") != uri) {
            return error(id, -32602, "Expected the selected open document")
        }
        if (name == "textDocument/completion") {
            val items = complete(text, params.path("position"))
                ?: return error(id, -32602, "Invalid position")
            return result(items)
        }
        val check = try {
            services.check(text)
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            SourceCheck.Unavailable
        }
        val items = when (check) {
            is SourceCheck.Passed -> emptyList()
            is SourceCheck.Rejected -> listOf(diagnostic(text, check))
            SourceCheck.Unavailable -> return error(id, -32803, "Draft checker unavailable")
        }
        return result(mapOf("kind" to "full", "items" to items))
    }

    private fun notify(name: String, params: JsonNode) {
        if (name == "exit") {
            document = null
            state = State.EXITED
            return
        }
        if (state == State.STARTING && name == "initialized") state = State.READY
        val file = params.path("textDocument")
        if (state != State.READY || file.path("uri").asString("") != uri) return
        val version = file.path("version")
        when (name) {
            "textDocument/didOpen" -> if (document == null && file.path("languageId").asString("") == languageId &&
                version.isInt && file.path("text").isString) {
                document = Document(version.intValue(), file.path("text").stringValue())
            }
            "textDocument/didChange" -> {
                val current = document ?: return
                if (!version.isInt || version.intValue() <= current.version) return
                // A partial update must never produce diagnostics against stale source.
                val changes = params.path("contentChanges")
                val full = changes.isArray && !changes.isEmpty && changes.values().all {
                    !it.has("range") && it.path("text").isString
                }
                val text = if (full) changes.path(changes.size() - 1).path("text").stringValue() else null
                document = Document(version.intValue(), text)
            }
            "textDocument/didClose" -> document = null
        }
    }

    private fun complete(text: String, position: JsonNode): List<Map<String, Any>>? {
        val line = position.path("line").takeIf { it.isInt && it.intValue() >= 0 }?.intValue() ?: return null
        val column = position.path("character").takeIf { it.isInt && it.intValue() >= 0 }?.intValue() ?: return null
        // String offsets count UTF-16 code units, including both halves of a supplementary character.
        val before = text.lineSequence().elementAtOrNull(line)?.take(column) ?: return null
        val token = before.takeLastWhile { it.isLetterOrDigit() || it in "_$./-" }
        val form = "($token"
        val prefix = if (before.endsWith(form) && services.complete(form).isNotEmpty()) form else token
        val edit = range(line, before.length - prefix.length, before.length)
        return services.complete(prefix).map {
            mapOf("label" to it.call, "detail" to it.function.returns,
                "textEdit" to mapOf("range" to edit, "newText" to it.call))
        }
    }

    private fun diagnostic(text: String, problem: SourceCheck.Rejected): Map<String, Any> {
        val lines = text.lines()
        val line = ((problem.line ?: 1) - 1).coerceIn(lines.indices)
        val column = ((problem.column ?: 1) - 1).coerceIn(0, lines[line].length)
        val location = if (problem.line == null) " (location unavailable)" else ""
        return mapOf("range" to range(line, column, column), "severity" to 1, "message" to problem.message + location)
    }

    private fun range(line: Int, start: Int, end: Int) = mapOf(
        "start" to mapOf("line" to line, "character" to start),
        "end" to mapOf("line" to line, "character" to end),
    )

    private fun error(id: JsonNode?, code: Int, message: String) =
        response(id, "error", mapOf("code" to code, "message" to message))

    private fun response(id: JsonNode?, key: String, value: Any?) =
        SandboxJson.mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to id, key to value))
}
