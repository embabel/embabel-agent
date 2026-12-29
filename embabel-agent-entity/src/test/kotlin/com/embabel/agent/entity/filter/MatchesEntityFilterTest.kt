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
package com.embabel.agent.entity.filter

import com.embabel.agent.data.filter.LabelFilter
import com.embabel.agent.data.filter.PropertyFilter
import com.embabel.agent.entity.model.SimpleNamedEntityData
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MatchesEntityFilterTest {

    private fun entity(vararg labels: String) = SimpleNamedEntityData(
        id = "e1",
        name = "Entity",
        description = "desc",
        labels = labels.toSet(),
        properties = emptyMap(),
    )

    @Test
    fun `null filter always matches`() {
        assertTrue(entity("Person").matchesEntityFilter(null))
    }

    @Test
    fun `matches when entity has overlapping label`() {
        val filter = LabelFilter.hasAnyLabel("Person", "Organization")

        assertTrue(entity("Person", "Employee").matchesEntityFilter(filter))
    }

    @Test
    fun `does not match when labels are disjoint`() {
        val filter = LabelFilter.hasAnyLabel("Organization")

        assertFalse(entity("Person").matchesEntityFilter(filter))
    }

    @Test
    fun `label matching is case sensitive`() {
        val filter = LabelFilter.hasAnyLabel("person")

        assertFalse(entity("Person").matchesEntityFilter(filter))
    }

    @Test
    fun `property eq filter matches entity properties`() {
        val entity = SimpleNamedEntityData(
            id = "e1",
            name = "Alice",
            description = "desc",
            labels = setOf("Person"),
            properties = mapOf("role" to "admin"),
        )

        assertTrue(entity.matchesEntityFilter(PropertyFilter.Eq(key = "role", value = "admin")))
        assertFalse(entity.matchesEntityFilter(PropertyFilter.Eq(key = "role", value = "guest")))
    }
}
