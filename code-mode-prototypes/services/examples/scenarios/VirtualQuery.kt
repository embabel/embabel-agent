package com.embabel.agent.codemode.prototype.services.scenarios

import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS

/**
 * Test adapter for a trusted on-demand graph. Start the JVM before the sandbox timer begins.
 * Each request gets a new graph. Only the statement and bindings originate in the guest.
 */
internal class VirtualQuery : AutoCloseable {
    private val json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
    private val process: Process
    init {
        val launcher = Path.of(System.getenv("CODE_MODE_VIRTUAL_QUERY"))
        require(launcher.isAbsolute && Files.isExecutable(launcher))
        process = ProcessBuilder(launcher.toString(), "--serve").redirectError(ProcessBuilder.Redirect.INHERIT).start()
        check(line(20) == "READY") { process.destroyForcibly(); "Virtual query provider failed to start" }
    }

    private fun line(timeout: Long): String {
        val read = FutureTask {
            val buffer = ByteArray(4096)
            var size = 0
            while (true) {
                val next = process.inputStream.read()
                if (next == 10) break
                check(next >= 0 && size < buffer.size) { "Incomplete or oversized graph reply" }
                buffer[size++] = next.toByte()
            }
            buffer.decodeToString(0, size, throwOnInvalidSequence = true)
        }
        Thread.ofVirtual().inheritInheritableThreadLocals(false).start(read)
        try {
            return read.get(timeout, SECONDS)
        } catch (failure: Exception) {
            process.destroyForcibly()
            throw failure
        }
    }

    @Synchronized
    fun read(statement: String, parameters: Map<String, Any>): List<Pair<String, Int>> {
        val payload = mapOf("customers" to Storefront.nodes, "orders" to Storefront.purchases,
            "statement" to statement, "parameters" to parameters)
        process.outputStream.apply {
            write(json.writeValueAsBytes(payload))
            write(10)
            flush()
        }
        val rows = json.readTree(line(3))
        require(rows.isArray && rows.size() <= 10)
        return rows.toList().map { row ->
            require(row.isObject && row.size() == 2 && row.path("customer").isString)
            val amount = row.path("score")
            require(amount.isIntegralNumber && amount.canConvertToInt())
            row.path("customer").stringValue() to amount.intValue()
        }
    }

    override fun close() {
        try {
            process.outputStream.close()
            check(process.waitFor(3, SECONDS) && process.exitValue() == 0)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
