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
package com.embabel.agent.data.filter

/**
 * Filter expression on the labels of a [com.embabel.agent.data.Datum], used by the filtering search contracts.
 *
 * Extends [ObjectFilter] to participate in the shared filter type hierarchy
 * while maintaining its own sealed hierarchy for exhaustive matching.
 *
 * ```kotlin
 * // Match data that have any of the specified labels
 * val filter = LabelFilter.hasAnyLabel("Person", "Organization")
 * ```
 */
sealed interface LabelFilter : ObjectFilter {

    /**
     * Matches data that have at least one of the specified labels.
     *
     * Labels are matched case-sensitively against [com.embabel.agent.data.Datum.labels].
     * Which results a store tests is the store's: the in-memory fallback tests entities only, and passes
     * other results, such as chunks, through unchanged.
     */
    data class HasAnyLabel(val labels: Set<String>) : LabelFilter {
        constructor(vararg labels: String) : this(labels.toSet())

        init {
            require(labels.isNotEmpty()) { "At least one label must be specified" }
        }
    }

    companion object {
        /**
         * Create a filter that matches data with any of the specified labels.
         */
        @JvmStatic
        fun hasAnyLabel(vararg labels: String): HasAnyLabel = HasAnyLabel(labels.toSet())

        /**
         * Create a filter that matches data with any of the specified labels.
         */
        @JvmStatic
        fun hasAnyLabel(labels: Set<String>): HasAnyLabel = HasAnyLabel(labels)

        /**
         * Create a filter that matches data with any of the specified labels.
         */
        @JvmStatic
        fun hasAnyLabel(labels: Collection<String>): HasAnyLabel = HasAnyLabel(labels.toSet())
    }
}
