package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.sandbox.api.SandboxJson
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.LanguageServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Test adapter. Only the compiler runs in Node. Its output goes to the existing JavaScript worker. */
internal object TypeScriptServer : LanguageServer {
    override val targetLanguageId = JavaScript.id
    override fun callForm(function: ServiceFunction) = JavaScript.callForm(function)
    override fun instructions(schema: ServiceSchema) = """
        Write only the TypeScript BODY of function main(input: Input): Report.
        Start directly with statements and return a Report. Do not write the function wrapper.
        Use synchronous strict ES2020. No imports, type assertions, any, Markdown or async.
        Call these services directly with positional arguments. Do not redeclare them.
    """.trimIndent() + "\n" + schema.typeScriptDeclarations()

    override fun prepare(source: String, schema: ServiceSchema): Preparation {
        val home = checkNotNull(System.getenv("TYPESCRIPT_HOME")) { "Set TYPESCRIPT_HOME to the compiler package" }
        val json = SandboxJson.mapper
        val request = json.writeValueAsBytes(mapOf("source" to source, "declarations" to schema.typeScriptDeclarations()))
        require(request.size <= 512 * 1024) { "Compiler request too large" }
        val process = ProcessBuilder("node", "--max-old-space-size=192", "services/examples/languages/typescript/check.cjs")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply {
                environment().clear()
                environment()["TYPESCRIPT_HOME"] = home
            }.start()
        try {
            // Bound both pipes and process exit. A compiler outage must never trigger an unchecked run.
            val response = CompletableFuture.supplyAsync {
                process.outputStream.use { it.write(request) }
                val bytes = process.inputStream.use { it.readNBytes(256 * 1024 + 1) }
                check(bytes.size <= 256 * 1024 && process.waitFor() == 0) { "Compiler unavailable" }
                json.readTree(bytes)
            }.get(10, TimeUnit.SECONDS)
            if (response.path("unavailable").asBoolean(false)) return Preparation.Unavailable
            if (!response.required("ok").booleanValue()) {
                fun position(field: String) = response.get(field)?.intValue()?.takeIf { it > 0 }
                return Preparation.Invalid(SourceCheck.Rejected(response.required("error").stringValue(),
                    position("line"), position("column")))
            }
            return Preparation.Ready(response.required("js").stringValue(), SourceCheck.TypeChecked)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
