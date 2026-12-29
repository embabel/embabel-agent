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
package com.embabel.agent.rag.filter

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Verifies [EntityFilter] construction. */
class EntityFilterTest {

    @Nested
    inner class FactoryMethods {

        @Test
        fun `secondary vararg constructor creates HasAnyLabel`() {
            val filter = EntityFilter.HasAnyLabel("Person", "Organization", "Person")

            assertEquals(setOf("Person", "Organization"), filter.labels)
        }

        @Test
        fun `vararg factory creates HasAnyLabel`() {
            val filter = EntityFilter.hasAnyLabel("Person", "Organization")

            assertEquals(setOf("Person", "Organization"), filter.labels)
        }

        @Test
        fun `set factory creates HasAnyLabel`() {
            val filter = EntityFilter.hasAnyLabel(setOf("Person"))

            assertEquals(setOf("Person"), filter.labels)
        }

        @Test
        fun `collection factory creates HasAnyLabel`() {
            val filter = EntityFilter.hasAnyLabel(listOf("Person", "Person", "Org"))

            assertEquals(setOf("Person", "Org"), filter.labels)
        }

        @Test
        fun `empty labels are rejected`() {
            assertFailsWith<IllegalArgumentException> {
                EntityFilter.hasAnyLabel()
            }
            assertFailsWith<IllegalArgumentException> {
                EntityFilter.hasAnyLabel(emptySet())
            }
            assertFailsWith<IllegalArgumentException> {
                EntityFilter.hasAnyLabel(emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                EntityFilter.HasAnyLabel(emptySet())
            }
        }
    }
}
