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
 * Filter expression for property-based filtering on key-value maps.
 *
 * A safe, composable expression tree that can be used for:
 * - **Metadata filtering**: Applied to metadata maps
 * - **Property filtering**: Applied to object property maps or typed entity fields
 * - **Guard conditions**: LLM-generatable expressions for safe condition evaluation
 *
 * Backends can translate this to native query syntax (Lucene field queries, Cypher WHERE clauses, etc.)
 * and fall back to [InMemoryPropertyFilter] for post-filtering when native filtering isn't available.
 *
 * **Limitation: Nested Properties Not Supported**
 *
 * Filters operate on top-level properties only. Nested property paths like `"address.city"` or
 * `"metadata.source"` are **not** supported. The filter key must match a direct key in the
 * target map or a top-level property on the target object.
 *
 * Kotlin users can use operator syntax for combining filters:
 * ```kotlin
 * val filter = (eq("owner", "alice") and gte("score", 0.8)) or eq("role", "admin")
 * val excluded = !eq("status", "deleted")
 * ```
 */
sealed interface PropertyFilter {

    /**
     * Logical NOT operator: `!filter`
     */
    operator fun not(): PropertyFilter = Not(this)

    /**
     * Logical AND infix: `filter1 and filter2`
     */
    infix fun and(other: PropertyFilter): PropertyFilter = And(listOf(this, other))

    /**
     * Logical OR infix: `filter1 or filter2`
     */
    infix fun or(other: PropertyFilter): PropertyFilter = Or(listOf(this, other))

    /**
     * Equals: properties[key] == value
     */
    data class Eq(val key: String, val value: Any) : PropertyFilter

    /**
     * Not equals: properties[key] != value
     */
    data class Ne(val key: String, val value: Any) : PropertyFilter

    /**
     * Greater than: properties[key] > value
     */
    data class Gt(val key: String, val value: Number) : PropertyFilter

    /**
     * Greater than or equal: properties[key] >= value
     */
    data class Gte(val key: String, val value: Number) : PropertyFilter

    /**
     * Less than: properties[key] < value
     */
    data class Lt(val key: String, val value: Number) : PropertyFilter

    /**
     * Less than or equal: properties[key] <= value
     */
    data class Lte(val key: String, val value: Number) : PropertyFilter

    /**
     * In list: properties[key] in values
     */
    data class In(val key: String, val values: List<Any>) : PropertyFilter

    /**
     * Not in list: properties[key] not in values
     */
    data class Nin(val key: String, val values: List<Any>) : PropertyFilter

    /**
     * Contains substring: properties[key].toString().contains(value)
     */
    data class Contains(val key: String, val value: String) : PropertyFilter

    /**
     * Contains substring (case-insensitive): properties[key].toString().lowercase().contains(value.lowercase())
     */
    data class ContainsIgnoreCase(val key: String, val value: String) : PropertyFilter

    /**
     * Equals (case-insensitive): properties[key].toString().lowercase() == value.lowercase()
     */
    data class EqIgnoreCase(val key: String, val value: String) : PropertyFilter

    /**
     * Starts with prefix: properties[key].toString().startsWith(value)
     */
    data class StartsWith(val key: String, val value: String) : PropertyFilter

    /**
     * Ends with suffix: properties[key].toString().endsWith(value)
     */
    data class EndsWith(val key: String, val value: String) : PropertyFilter

    /**
     * Regex pattern match: properties[key].toString().matches(Regex(pattern))
     *
     * Uses Java/Kotlin regex syntax. For case-insensitive matching,
     * use the (?i) flag at the start of the pattern.
     */
    data class Like(val key: String, val pattern: String) : PropertyFilter

    /**
     * Element membership in a collection-valued property: value in properties[key].
     *
     * The inverse direction of [In]: where `In` tests a scalar property against a
     * given list of values, `HasElement` tests a given value against a LIST property
     * (e.g. a `visibleTo` array of principal ids on a node). A missing key or a
     * non-collection property does not match.
     */
    data class HasElement(val key: String, val value: Any) : PropertyFilter

    /**
     * Logical AND: all filters must match
     */
    data class And(val filters: List<PropertyFilter>) : PropertyFilter {
        constructor(vararg filters: PropertyFilter) : this(filters.toList())
    }

    /**
     * Logical OR: at least one filter must match
     */
    data class Or(val filters: List<PropertyFilter>) : PropertyFilter {
        constructor(vararg filters: PropertyFilter) : this(filters.toList())
    }

    /**
     * Logical NOT: filter must not match
     */
    data class Not(val filter: PropertyFilter) : PropertyFilter

    companion object {
        /**
         * DSL builder for creating filters
         */
        @JvmStatic
        fun eq(key: String, value: Any) = Eq(key, value)
        @JvmStatic
        fun ne(key: String, value: Any) = Ne(key, value)
        @JvmStatic
        fun gt(key: String, value: Number) = Gt(key, value)
        @JvmStatic
        fun gte(key: String, value: Number) = Gte(key, value)
        @JvmStatic
        fun lt(key: String, value: Number) = Lt(key, value)
        @JvmStatic
        fun lte(key: String, value: Number) = Lte(key, value)
        @JvmStatic
        fun `in`(key: String, values: List<Any>) = In(key, values)
        @JvmStatic
        fun `in`(key: String, vararg values: Any) = In(key, values.toList())
        @JvmStatic
        fun nin(key: String, values: List<Any>) = Nin(key, values)
        @JvmStatic
        fun nin(key: String, vararg values: Any) = Nin(key, values.toList())
        @JvmStatic
        fun contains(key: String, value: String) = Contains(key, value)
        @JvmStatic
        fun containsIgnoreCase(key: String, value: String) = ContainsIgnoreCase(key, value)
        @JvmStatic
        fun eqIgnoreCase(key: String, value: String) = EqIgnoreCase(key, value)
        @JvmStatic
        fun startsWith(key: String, value: String) = StartsWith(key, value)
        @JvmStatic
        fun endsWith(key: String, value: String) = EndsWith(key, value)
        @JvmStatic
        fun like(key: String, pattern: String) = Like(key, pattern)
        @JvmStatic
        fun hasElement(key: String, value: Any) = HasElement(key, value)
        @JvmStatic
        fun and(vararg filters: PropertyFilter) = And(filters.toList())
        @JvmStatic
        fun or(vararg filters: PropertyFilter) = Or(filters.toList())
        @JvmStatic
        fun not(filter: PropertyFilter) = Not(filter)
    }
}
