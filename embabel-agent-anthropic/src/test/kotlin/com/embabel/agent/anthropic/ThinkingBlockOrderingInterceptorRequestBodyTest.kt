/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.anthropic

import com.anthropic.core.RequestOptions
import com.anthropic.core.http.HttpClient
import com.anthropic.core.http.HttpMethod
import com.anthropic.core.http.HttpRequest
import com.anthropic.core.http.HttpRequestBody
import com.anthropic.core.http.HttpResponse
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.concurrent.CompletableFuture

class ThinkingBlockOrderingInterceptorRequestBodyTest {

    private val mapper = ObjectMapper()

    private class CapturingClient : HttpClient {
        var sent: HttpRequest? = null
        override fun execute(request: HttpRequest, requestOptions: RequestOptions): HttpResponse {
            sent = request
            throw StopSignal()
        }

        override fun executeAsync(
            request: HttpRequest,
            requestOptions: RequestOptions,
        ): CompletableFuture<HttpResponse> = throw UnsupportedOperationException()

        override fun close() {}
    }

    private class StopSignal : RuntimeException()

    private fun run(request: HttpRequest): HttpRequest {
        val client = CapturingClient()
        val intercepted = ThinkingBlockOrderingInterceptor.asInterceptor().intercept(client)
        try {
            intercepted.execute(request, RequestOptions.none())
        } catch (_: StopSignal) {
        }
        return client.sent!!
    }

    private val misordered = """
        {"thinking":{"type":"enabled"},"messages":[{"role":"assistant","content":[
        {"type":"text","text":"hi"},
        {"type":"thinking","thinking":"hmm","signature":"s"},
        {"type":"tool_use","id":"t1","name":"x","input":{}}]}]}
    """.trimIndent()

    private fun post(body: HttpRequestBody?): HttpRequest =
        HttpRequest.builder().method(HttpMethod.POST).baseUrl("http://localhost").apply {
            if (body != null) body(body)
        }.build()

    @Test
    fun `bodyOf reads body of current SDK request`() {
        val body = HttpRequestBody.ofJson(mapper.readTree(misordered))
        assertSame(body, ThinkingBlockOrderingInterceptor.bodyOf(post(body)))
    }

    @Test
    fun `bodyOf returns null when request has no body`() {
        assertNull(ThinkingBlockOrderingInterceptor.bodyOf(post(null)))
    }

    @Test
    fun `unwrapBody handles plain body as returned by SDK 2x`() {
        val body = HttpRequestBody.ofJson(mapper.readTree("{}"))
        assertSame(body, ThinkingBlockOrderingInterceptor.unwrapBody(body))
        assertNull(ThinkingBlockOrderingInterceptor.unwrapBody(null))
    }

    @Test
    fun `unwrapBody handles Optional body as returned by SDK 3x`() {
        val body = HttpRequestBody.ofJson(mapper.readTree("{}"))
        assertSame(body, ThinkingBlockOrderingInterceptor.unwrapBody(Optional.of(body)))
        assertNull(ThinkingBlockOrderingInterceptor.unwrapBody(Optional.empty<HttpRequestBody>()))
    }

    @Test
    fun `interceptor reorders blocks in forwarded request`() {
        val sent = run(post(HttpRequestBody.ofJson(mapper.readTree(misordered))))
        val root = mapper.readTree(bytes(ThinkingBlockOrderingInterceptor.bodyOf(sent.buffered())!!)) as ObjectNode
        val types = root["messages"][0]["content"].map { it["type"].asText() }
        assertEquals(listOf("thinking", "text", "tool_use"), types)
    }

    @Test
    fun `interceptor forwards request without body unchanged`() {
        val request = post(null)
        assertSame(request, run(request))
    }

    private fun bytes(body: HttpRequestBody): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        body.writeTo(out)
        return out.toByteArray()
    }
}
