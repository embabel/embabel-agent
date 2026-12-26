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
package com.embabel.agent.a2a.server

import com.embabel.agent.a2a.server.spi.A2AServerExtension
import io.a2a.spec.JSONRPCResponse
import io.a2a.spec.NonStreamingJSONRPCRequest
import io.a2a.spec.StreamingJSONRPCRequest
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/**
 * Handles JSON-RPC requests according to the A2A protocol.
 */
interface A2ARequestHandler {

    /**
     * Handle a JSON-RPC request according to the A2A protocol.
     * @param request the JSON-RPC request
     * @return the JSON-RPC response
     */
    fun handleJsonRpc(request: NonStreamingJSONRPCRequest<*>): JSONRPCResponse<*>

    /**
     * Handles a request for which extensions were activated. Each session's hooks apply to this
     * request only, and every session is closed when the request ends.
     * A handler that only overrides [handleJsonRpc] without sessions ignores them.
     */
    fun handleJsonRpc(
        request: NonStreamingJSONRPCRequest<*>,
        sessions: List<A2AServerExtension.Session>,
    ): JSONRPCResponse<*> = handleJsonRpc(request)

    /**
     * Handles a streaming JSON-RPC request using Server-Sent Events (SSE).
     * This method is called when a client requests a streaming response for methods like "message/stream".
     *
     * The default implementation throws [UnsupportedOperationException] as streaming is not supported.
     * Override this method in implementations that support streaming responses.
     *
     * @param request The JSON-RPC request containing the method name, parameters, and request ID
     * @return An [SseEmitter] that will be used to send streaming events to the client
     * @throws UnsupportedOperationException if streaming is not supported by this implementation
     * @see SseEmitter
     * @see StreamingJSONRPCRequest
     */
    fun handleJsonRpcStream(request: StreamingJSONRPCRequest<*>): SseEmitter {
        throw UnsupportedOperationException("Streaming not supported by this implementation")
    }

    /**
     * Handles a streaming request and answers with [requestId].
     * The SDK request holds a string when the id is a number it cannot store as an int,
     * so [requestId] is the id as sent and may differ from [StreamingJSONRPCRequest.getId].
     * A handler that only overrides [handleJsonRpcStream] keeps that behavior.
     */
    fun handleJsonRpcStream(request: StreamingJSONRPCRequest<*>, requestId: Any?): SseEmitter =
        handleJsonRpcStream(request)

    /**
     * Handles a streaming request for which extensions were activated, like [handleJsonRpc] with
     * sessions. A handler that does not override this ignores them.
     */
    fun handleJsonRpcStream(
        request: StreamingJSONRPCRequest<*>,
        requestId: Any?,
        sessions: List<A2AServerExtension.Session>,
    ): SseEmitter = handleJsonRpcStream(request, requestId)
}
