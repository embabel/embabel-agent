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

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/**
 * A stream, plus the extension URIs that were activated for it: the streaming counterpart of
 * [A2AHandledRequest]. The web layer echoes those URIs back to the client.
 */
data class A2AHandledStream(
    val emitter: SseEmitter,
    val activatedExtensionUris: Set<String> = emptySet(),
)
