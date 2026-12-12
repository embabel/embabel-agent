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
package com.embabel.agent.api.tool.config

import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configuration for tool loop execution.
 *
 * Externalized via properties:
 * ```yaml
 * embabel:
 *   agent:
 *     platform:
 *       toolloop:
 *         type: default              # default | parallel
 *         max-iterations: 20       # cap for calls that set none of their own
 *         tool-not-found:
 *           max-retries: 3
 *           min-token-length: 3
 *           min-token-similarity: 0.25  # Jaccard token similarity threshold (0.0-1.0)
 *         parallel:
 *           per-tool-timeout: 30s
 *           batch-timeout: 60s
 * ```
 *
 * ## Threading and context propagation
 *
 * Parallel tool execution uses the [com.embabel.agent.api.common.Asyncer] bean,
 * which is the single extension point for controlling threading behavior and
 * propagating execution context (e.g., security context, MDC) to tool execution threads.
 *
 * To customize threading, provide a custom `Asyncer` bean rather than using
 * executor configuration properties.
 *
 * @see com.embabel.agent.api.common.Asyncer
 */
@ConfigurationProperties("embabel.agent.platform.toolloop")
data class ToolLoopConfiguration(
    val type: ToolLoopType = ToolLoopType.DEFAULT,
    /**
     * Iteration cap for every tool loop whose call sets no cap of its own.
     * A per-call cap, such as [com.embabel.agent.api.common.PromptRunner.withMaxToolIterations]
     * or an agentic tool's `maxIterations`, takes precedence.
     */
    val maxIterations: Int = DEFAULT_MAX_ITERATIONS,
    val parallel: ParallelModeProperties = ParallelModeProperties(),
    val toolNotFound: ToolNotFoundProperties = ToolNotFoundProperties(),
    val emptyResponse: EmptyResponseProperties = EmptyResponseProperties(),
) {

    init {
        requirePositiveIterationCap(maxIterations, "embabel.agent.platform.toolloop.max-iterations")
    }

    companion object {
        const val DEFAULT_MAX_ITERATIONS = 20
    }

    /**
     * Type of tool loop to use.
     */
    enum class ToolLoopType {
        /** Sequential tool execution (default) */
        DEFAULT,
        /** Parallel tool execution (experimental) */
        PARALLEL,
    }

    /**
     * Properties for parallel mode tool execution.
     * Only applicable when [type] is [ToolLoopType.PARALLEL].
     */
    data class ParallelModeProperties(
        /** Timeout for individual tool execution */
        val perToolTimeout: Duration = Duration.ofSeconds(30),
        /** Timeout for entire batch of parallel tools */
        val batchTimeout: Duration = Duration.ofSeconds(60),
        /**
         * Type of executor to use for parallel execution.
         *
         * @deprecated Since 0.3.5 Provide a custom [com.embabel.agent.api.common.Asyncer] bean instead.
         * This property is ignored when an Asyncer bean is available (the default in Spring).
         */
        @Deprecated(
            message = "Provide a custom Asyncer bean instead. This property is ignored when an Asyncer bean is available.",
            level = DeprecationLevel.WARNING,
        )
        val executorType: ExecutorType = ExecutorType.VIRTUAL,
        /**
         * Pool size when using [ExecutorType.FIXED].
         *
         * @deprecated Since 0.3.5. Provide a custom [com.embabel.agent.api.common.Asyncer] bean instead.
         * This property is ignored when an Asyncer bean is available (the default in Spring).
         */
        @Deprecated(
            message = "Provide a custom Asyncer bean instead. This property is ignored when an Asyncer bean is available.",
            level = DeprecationLevel.WARNING,
        )
        val fixedPoolSize: Int = 10,
        /**
         * Timeout for executor shutdown on factory close.
         *
         * @deprecated Since 0.3.5. Provide a custom [com.embabel.agent.api.common.Asyncer] bean instead.
         * This property is ignored when an Asyncer bean is available (the default in Spring).
         */
        @Deprecated(
            message = "Provide a custom Asyncer bean instead. This property is ignored when an Asyncer bean is available.",
            level = DeprecationLevel.WARNING,
        )
        val shutdownTimeout: Duration = Duration.ofSeconds(5),
    )

    /**
     * Type of executor for parallel tool execution.
     *
     * @deprecated Since 0.3.5. Provide a custom [com.embabel.agent.api.common.Asyncer] bean instead.
     */
    @Deprecated(
        message = "Provide a custom Asyncer bean instead.",
        level = DeprecationLevel.WARNING,
    )
    enum class ExecutorType {
        /** Virtual threads (Java 21+, recommended) */
        VIRTUAL,
        /** Fixed thread pool */
        FIXED,
        /** Cached thread pool */
        CACHED,
    }

    /**
     * Properties for tool-not-found auto-correction behavior.
     */
    data class ToolNotFoundProperties(
        /** Maximum consecutive tool-not-found retries before throwing */
        val maxRetries: Int = 3,
        /**
         * Minimum token length for token-based matching.
         *
         * @deprecated Since 0.4.0. Use [minTokenLength] instead. This property is retained
         * for backward compatibility and will be removed in a future release.
         */
        @Deprecated(
            message = "Use minTokenLength instead",
            replaceWith = ReplaceWith("minTokenLength"),
            level = DeprecationLevel.WARNING,
        )
        val minFuzzyLength: Int? = null,
        /** Minimum token length for token-based matching */
        val minTokenLength: Int? = null,
        /** Minimum Jaccard token similarity (0.0-1.0) for fuzzy matching */
        val minTokenSimilarity: Double = 0.25,
    )

    /**
     * Properties for empty-response handling.
     *
     * When an LLM (typically a weak open-weights chat model) returns
     * blank text with no tool calls, the loop can either exit with
     * empty content (current behaviour) or feed a synthetic nudge back
     * to the LLM to give it one more chance.
     *
     * `maxRetries: 0` (the default) preserves the existing behaviour —
     * the loop exits and the rendering layer surfaces
     * [com.embabel.chat.EmptyLlmResponseException]. Any value > 0
     * activates the retry policy with the configured nudge message.
     */
    data class EmptyResponseProperties(
        /**
         * Maximum consecutive empty-response retries before throwing
         * [com.embabel.chat.EmptyLlmResponseException]. `0` (default)
         * disables the retry path entirely and falls back to the
         * existing exit-and-let-caller-handle behaviour.
         */
        val maxRetries: Int = 0,
        /**
         * Message appended to the conversation as a synthetic
         * [com.embabel.chat.UserMessage] to nudge the LLM. Only used
         * when [maxRetries] > 0.
         */
        val nudgeMessage: String =
            "Your previous turn produced no response. " +
                "Take ONE concrete action that progresses toward answering the user's most recent question — " +
                "either call a tool to gather what you still need, or write the answer using the information you already have. " +
                "Do not stay silent.",
    )
}

/**
 * Reject an iteration cap of zero or less when one is set: such a loop would stop before any model call.
 * Every place that accepts a cap checks it here, so they all report it the same way.
 */
internal fun requirePositiveIterationCap(cap: Int?, name: String) {
    require(cap == null || cap > 0) { "$name must be positive, was $cap" }
}
