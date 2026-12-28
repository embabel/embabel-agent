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
package com.embabel.common.util

/**
 * Picks the API key for a model provider.
 *
 * Uses [envApiKey] (the environment variable) if it isn't blank, else [propertyApiKey]
 * (the configuration property) if it isn't blank, else throws [IllegalStateException]
 * with [missingKeyMessage]. Spaces around the key are removed.
 *
 * A blank environment variable counts as unset: Docker Compose passes
 * `OPENAI_API_KEY=${OPENAI_API_KEY:-}`, which sets the variable to an empty string.
 */
fun resolveApiKey(envApiKey: String?, propertyApiKey: String?, missingKeyMessage: String): String =
    envApiKey?.trim()?.takeIf { it.isNotEmpty() }
        ?: propertyApiKey?.trim()?.takeIf { it.isNotEmpty() }
        ?: error(missingKeyMessage)
