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
package com.embabel.agent.a2a.server.spi

import io.a2a.spec.MessageSendParams

/**
 * What an extension sees of one inbound request. Core reads the extension URIs the client asked
 * for from the transport (the `A2A-Extensions` header, or `X-A2A-Extensions` in A2A 0.3) and passes
 * them here, so an extension never deals with the transport itself.
 *
 * Fields are only ever added, so existing extensions keep compiling.
 *
 * @property requestedUris every extension URI the client asked for, including ones this server
 * does not support
 * @property params the request's message and configuration
 */
data class A2AExtensionRequest(
    val requestedUris: Set<String>,
    val params: MessageSendParams,
)
