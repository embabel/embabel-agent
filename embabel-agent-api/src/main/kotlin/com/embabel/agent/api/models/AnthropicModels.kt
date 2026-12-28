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
package com.embabel.agent.api.models

/**
 * Provides constants for Anthropic AI model identifiers.
 * This class contains the latest model versions for Claude AI models offered by Anthropic.
 */
class AnthropicModels {

    companion object {

        @Suppress("kotlin:S1133")
        @Deprecated(
            "Retired by Anthropic on 2026-02-19 and no longer in the model catalog",
            ReplaceWith("CLAUDE_SONNET_5_5"),
        )
        const val CLAUDE_37_SONNET = "claude-3-7-sonnet-latest"

        @Deprecated(
            "Retired by Anthropic on 2026-02-19 and no longer in the model catalog",
            ReplaceWith("CLAUDE_HAIKU_4_5"),
        )
        const val CLAUDE_35_HAIKU = "claude-3-5-haiku-latest"

        @Suppress("kotlin:S1133")
        @Deprecated(
            "Retired by Anthropic on 2026-06-15 and no longer in the model catalog",
            ReplaceWith("CLAUDE_OPUS_5_5"),
        )
        const val CLAUDE_40_OPUS = "claude-opus-4-20250514"

        @Suppress("kotlin:S1133")
        @Deprecated(
            "Retired by Anthropic on 2026-11-30 and no longer in the model catalog",
            ReplaceWith("CLAUDE_SONNET_5_5"),
        )
        const val CLAUDE_SONNET_4_5 = "claude-sonnet-4-5"

        const val CLAUDE_HAIKU_4_5 = "claude-haiku-4-5"

        const val CLAUDE_OPUS_4_6 = "claude-opus-4-6"

        const val CLAUDE_SONNET_4_6 = "claude-sonnet-4-6"

        const val CLAUDE_OPUS_4_8 = "claude-opus-4-8"

        const val CLAUDE_FABLE_5_1 = "claude-fable-5-1"

        const val CLAUDE_OPUS_5_5 = "claude-opus-5-5"

        const val CLAUDE_SONNET_5_5 = "claude-sonnet-5-5"

        const val CLAUDE_HAIKU_5_5 = "claude-haiku-5-5"

        const val PROVIDER = "Anthropic"
    }
}
