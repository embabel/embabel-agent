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
package com.embabel.agent.a2a

internal const val A2A_CONTEXT_ID_SPAN_KEY = "a2a.context_id"
internal const val A2A_TASK_ID_KEY = "a2a.task_id"
internal const val A2A_METHOD_KEY = "a2a.method"
internal const val A2A_METHOD_SEND_VALUE = "message/send"
internal const val A2A_METHOD_STREAM_VALUE = "message/stream"
internal const val A2A_MESSAGE_SEND = "a2a.message.send"
internal const val A2A_MESSAGE_STREAM = "a2a.message.stream"
internal const val A2A_CLIENT_SEND = "a2a.client.send"

/** A2A 1.0 name of the header that carries extension URIs, in the request and in the server's echo. */
internal const val A2A_EXTENSIONS_HEADER = "A2A-Extensions"

/** A2A 0.3 name of the same header. A server accepts both, so 0.3 and 1.0 clients can use the same server. */
internal const val A2A_EXTENSIONS_HEADER_V0_3 = "X-A2A-Extensions"
