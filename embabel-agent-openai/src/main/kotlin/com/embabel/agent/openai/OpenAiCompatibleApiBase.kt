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
package com.embabel.agent.openai

private val EXPLICIT_API_VERSION = Regex("/v[0-9]+$")

/**
 * Base URL the openai-java SDK should use for a local OpenAI-compatible runner.
 *
 * The SDK appends `/chat/completions` and `/embeddings` to this base, so the base
 * must end at the API version. An explicit `/v<digits>` suffix is kept.
 * Otherwise [apiVersion] is appended.
 *
 * `trimStart('/')` drops a leading slash on [apiVersion] after `trim()`,
 * so the path is not `//v1`:
 * - `"/v1"` -> segment `v1`
 * - `"v1"` -> segment `v1`
 * - `" /v1"` -> `trim()` gives `"/v1"`, then `trimStart('/')` gives `v1`
 *
 * Docker Model Runner and LM Studio share this rule. This function does not
 * remove an `/api` path; the LM Studio caller does that first. Other
 * OpenAI-compatible providers pass their base URL through unchanged.
 *
 * Docker Model Runner:
 * - `http://localhost:12434/engines`, `v1` -> `http://localhost:12434/engines/v1`
 * - `http://localhost:12434/engines/`, `v5` -> `http://localhost:12434/engines/v5`
 * - `http://localhost:12434/engines/v3`, `v1` -> `http://localhost:12434/engines/v3`
 *
 * LM Studio:
 * - `http://localhost:1234`, `v1` -> `http://localhost:1234/v1`
 * - `http://localhost:1234`, `/v1` -> `http://localhost:1234/v1`
 * - `http://localhost:1234/v2`, `v1` -> `http://localhost:1234/v2`
 */
fun openAiCompatibleApiBase(baseUrl: String, apiVersion: String): String {
    val trimmed = baseUrl.trimEnd('/')
    if (EXPLICIT_API_VERSION.containsMatchIn(trimmed)) {
        return trimmed
    }
    return "$trimmed/${apiVersion.trim().trimStart('/')}"
}
