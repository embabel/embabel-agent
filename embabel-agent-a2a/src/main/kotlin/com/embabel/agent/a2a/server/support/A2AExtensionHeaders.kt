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
package com.embabel.agent.a2a.server.support

import com.embabel.agent.a2a.A2A_EXTENSIONS_HEADER
import com.embabel.agent.a2a.A2A_EXTENSIONS_HEADER_V0_3

private val EXTENSION_HEADERS = listOf(A2A_EXTENSIONS_HEADER, A2A_EXTENSIONS_HEADER_V0_3)

/**
 * The extension URIs a client asked for. The A2A specification sends them as a comma-separated
 * list in a request header, and HTTP allows the header to repeat, so every value of both header
 * names is read. Entries are trimmed and blanks dropped. URIs are kept as sent, including any this
 * server does not support: matching them against the declared extensions is the card handler's job.
 *
 * @param headerValues every value of the named header, empty when the request has none; header
 * names are matched without regard to case, as HTTP requires
 */
internal fun requestedExtensionUris(headerValues: (String) -> List<String>): Set<String> =
    EXTENSION_HEADERS
        .flatMap(headerValues)
        .flatMap { it.split(',') }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toCollection(LinkedHashSet())

/**
 * The extension header names the client used, so the server echoes the activated URIs under the
 * same names. A client that sent neither gets no echo.
 */
internal fun extensionHeaderNamesUsed(headerValues: (String) -> List<String>): List<String> =
    EXTENSION_HEADERS.filter { headerValues(it).isNotEmpty() }
