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
package com.embabel.agent.entity.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NamedEntityPropertiesToPersistTest {

    @Test
    fun `propertiesToPersist of a NamedEntity keeps its null uri`() {
        val person = TestPerson(id = "p1", name = "Ada", description = "A person")

        assertEquals(mapOf("id" to "p1", "uri" to null), person.propertiesToPersist())
    }
}
