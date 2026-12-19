package com.embabel.agent.codemode.prototype.services.remote

import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class RemoteFramesTest {
    private val container = "123456789012" + "a".repeat(52)
    private val hash = RemoteProvider.sha256("source")
    private val ready = """{"type":"ready","run":"42","worker":"123456789012","sha256":"$hash",
        "platform":"linux","arch":"x64","node":"v26"}"""
    private val call = """{"type":"call","seq":1,"operation":"read","args":{}}"""
    private val result = """{"type":"result","calls":0,"value":null}"""
    private val sessions = mutableListOf<Session>()
    private val calls = mutableListOf<String>()

    private fun exchange(vararg frames: String, prefix: String? = null, tail: ByteArray = byteArrayOf()): AttemptEnd {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            for (frame in frames) {
                val payload = frame.toByteArray()
                out.writeInt(payload.size)
                out.write(payload)
            }
            out.write(tail)
        }
        val input = DataInputStream(bytes.toByteArray().inputStream())
        return RemoteFrames(input, "42", "source", { container }, prefix, sessions::add).exchange { _, seq, op, args ->
            calls.add("$seq $op $args")
            null
        }
    }

    @Test
    fun `ordered calls and matching result succeed`() {
        val done = """{"type":"result","calls":2,"value":["ok"]}"""
        assertEquals(AttemptEnd.Returned("""["ok"]"""), exchange(ready, call, call.replace(":1", ":2"), done))
        assertEquals(listOf("1 read {}", "2 read {}"), calls)
        assertEquals("linux/x64 Node v26", sessions.single().runtime)
        assertEquals(listOf("read", "read"), sessions.single().operations)
    }

    @Test
    fun `each runtime supports pure results and its failure format`() {
        assertEquals(AttemptEnd.Returned("null"), exchange(ready, result))
        assertEquals(AttemptEnd.TimedOut, exchange(ready, """{"type":"timeout"}"""))
        assertEquals(AttemptEnd.Failed("Remote JavaScript failed"), exchange(ready, """{"type":"failed"}"""))
        val failures = mapOf(
            "SpEL " to """{"type":"failed","code":"BAD","position":0}""",
            "SCI via Babashka " to """{"type":"failed","error":"BAD"}""",
        )
        for ((prefix, failure) in failures) {
            val hello = ready.replace("\"node\":\"v26\"", "\"runtime\":\"${prefix}1\"")
            assertEquals(AttemptEnd.Returned("null"), exchange(hello, result, prefix = prefix))
            assertEquals(AttemptEnd.Lost, exchange(hello, result, prefix = "other"))
            assertEquals(AttemptEnd.Failed("Remote evaluation failed"),
                exchange(hello, failure, prefix = prefix))
            assertEquals("BAD", sessions.last().diagnostic)
        }
    }

    @Test
    fun `only a matching ready can start a session`() {
        for (first in listOf(call, result, """{"type":"timeout"}""", """{"type":"failed"}""",
            ready.replace("\"42\"", "42"), ready.replace("\"123456789012\"", "123456789012"),
            ready.replace(hash, "wrong"), ready.replace("linux", "other"), ready.replace("\"x64\"", "true"),
            ready.replace("\"v26\"", "26"), ready.replace("node", "missing"), ready.replace("v26", ""))) {
            assertEquals(AttemptEnd.Lost, exchange(first, result), first)
        }
        assertEquals(0, sessions.size)
        assertEquals(AttemptEnd.Lost, exchange(ready, ready, result))
        assertEquals(1, sessions.size)
        assertEquals(0, calls.size)
    }

    @Test
    fun `invalid calls never dispatch or recover`() {
        for (seq in listOf("0", "2", "1.0", "1e0", "\"1\"", "true", "null", "4294967297")) {
            assertEquals(AttemptEnd.Lost, exchange(ready, call.replace(":1", ":$seq"), result), seq)
        }
        for (bad in listOf(call.replace("\"read\"", "1"), call.replace("{}", "[]"),
            call.replace("{}", """{"x":1,"x":2}"""), call + " {}", call.replace(":1", """:0,"seq":1"""))) {
            assertEquals(AttemptEnd.Lost, exchange(ready, bad, result), bad)
        }
        assertEquals(0, calls.size)
        assertEquals(AttemptEnd.Lost, exchange(ready, call, call, result))
        assertEquals(1, calls.size)
    }

    @Test
    fun `success requires one complete unambiguous result and EOF`() {
        for (count in listOf("1", "0.0", "\"0\"", "false", "4294967296")) {
            assertEquals(AttemptEnd.Lost, exchange(ready, result.replace(":0", ":$count")), count)
        }
        for (bad in listOf(result + " null", result + "!", result.replace("value", "other"),
            result.replace("null", """1,"value":null"""), "[]", "null", "", """{"type":"unknown"}""")) {
            assertEquals(AttemptEnd.Lost, exchange(ready, bad), bad)
        }
        assertEquals(AttemptEnd.Lost, exchange(ready, call, result))
        assertEquals(AttemptEnd.Lost, exchange(ready, result, ready))
        assertEquals(AttemptEnd.Lost, exchange(ready, result, tail = byteArrayOf(0)))
        assertEquals(AttemptEnd.Lost, exchange(ready, tail = byteArrayOf(0, 0, 0, 2, 123)))
    }

    @Test
    fun `failure metadata must have the declared types`() {
        for (bad in listOf(
            """{"type":"failed","code":true}""",
            """{"type":"failed","error":null}""",
            """{"type":"failed","code":"BAD","position":"0"}""",
        )) {
            assertEquals(AttemptEnd.Lost, exchange(ready, bad, result), bad)
        }
    }

    @Test
    fun `invalid UTF-8 cannot become a replacement character in a successful value`() {
        val payload = result.replace("null", "\"x\"").toByteArray()
        payload[payload.indexOf('x'.code.toByte())] = -1
        val tail = byteArrayOf(0, 0, 0, payload.size.toByte()) + payload
        assertEquals(AttemptEnd.Lost, exchange(ready, tail = tail))
    }

    @Test
    fun `only the first 64 calls reach the host`() {
        val requests = Array(65) { call.replace(":1", ":${it + 1}") }
        assertEquals(AttemptEnd.Failed("Worker call limit exceeded"), exchange(ready, *requests))
        assertEquals(64, calls.size)
    }
}
