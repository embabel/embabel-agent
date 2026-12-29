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

import com.embabel.agent.core.JvmType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

interface Team : NamedEntity

interface Coach : NamedEntity {

    @Relationship(name = "TRAINS")
    fun getSquad(): Team?
}

class RelationshipTest {

    @Test
    fun `deriveRelationshipName keeps a name that is not a getter`() {
        assertEquals("HAS_FRIENDS", deriveRelationshipName("friends"))
        assertEquals("HAS_MANAGER_OF", deriveRelationshipName("managerOf"))
    }

    /**
     * JvmType in embabel-agent-api finds this annotation by its class name, as a string, because
     * api can't depend on this module. Moving or renaming [Relationship] must update that string.
     */
    @Test
    fun `JvmType reads the name given by the Relationship annotation`() {
        val relationship = JvmType(Coach::class.java).relationships.single()

        assertEquals("TRAINS", relationship.name)
        assertEquals(Team::class.java.name, relationship.type.name)
    }
}
