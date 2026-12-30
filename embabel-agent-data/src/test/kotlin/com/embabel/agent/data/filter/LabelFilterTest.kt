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

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Verifies [LabelFilter] construction, and that the map evaluator beside it leaves label filters alone. */
class LabelFilterTest {

    @Nested
    inner class FactoryMethods {

        @Test
        fun `secondary vararg constructor creates HasAnyLabel`() {
            val filter = LabelFilter.HasAnyLabel("Person", "Organization", "Person")

            assertEquals(setOf("Person", "Organization"), filter.labels)
        }

        @Test
        fun `vararg factory creates HasAnyLabel`() {
            val filter = LabelFilter.hasAnyLabel("Person", "Organization")

            assertEquals(setOf("Person", "Organization"), filter.labels)
        }

        @Test
        fun `set factory creates HasAnyLabel`() {
            val filter = LabelFilter.hasAnyLabel(setOf("Person"))

            assertEquals(setOf("Person"), filter.labels)
        }

        @Test
        fun `collection factory creates HasAnyLabel`() {
            val filter = LabelFilter.hasAnyLabel(listOf("Person", "Person", "Org"))

            assertEquals(setOf("Person", "Org"), filter.labels)
        }

        @Test
        fun `empty labels are rejected`() {
            assertFailsWith<IllegalArgumentException> {
                LabelFilter.hasAnyLabel()
            }
            assertFailsWith<IllegalArgumentException> {
                LabelFilter.hasAnyLabel(emptySet())
            }
            assertFailsWith<IllegalArgumentException> {
                LabelFilter.hasAnyLabel(emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                LabelFilter.HasAnyLabel(emptySet())
            }
        }
    }

    @Nested
    inner class MapEvaluation {

        @Test
        fun `InMemoryPropertyFilter never matches a label filter, which needs an evaluator that reads labels`() {
            val filter = LabelFilter.hasAnyLabel("Person")

            assertFalse(InMemoryPropertyFilter.matches(filter, mapOf("labels" to setOf("Person"))))
            assertFalse(InMemoryPropertyFilter.matches(filter and PropertyFilter.eq("a", 1), mapOf("a" to 1)))
        }
    }
}
