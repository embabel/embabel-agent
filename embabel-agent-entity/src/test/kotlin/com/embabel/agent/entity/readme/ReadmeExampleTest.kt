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
package com.embabel.agent.entity.readme

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.data.RetrievableIdentifier
import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.entity.model.Relationship
import com.embabel.agent.entity.model.SimpleNamedEntityData
import com.embabel.agent.entity.model.deriveRelationshipName
import com.embabel.agent.entity.service.NamedEntityDataRepository
import com.embabel.agent.entity.service.RelationshipData
import com.embabel.agent.entity.service.support.InMemoryNamedEntityDataRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// As in the README
interface Company : NamedEntity

interface Person : NamedEntity {

    @get:Relationship(name = "WORKS_FOR")
    val employer: Company?
}

/**
 * Runs the Usage example of this module's README, so that the example keeps compiling
 * against the real signatures and gives the output it shows. Keep the two in step.
 */
class ReadmeExampleTest {

    @Test
    fun `the saved edge is read through the typed instance`() {
        val repository: NamedEntityDataRepository = InMemoryNamedEntityDataRepository(
            DataDictionary.fromClasses("people", Person::class.java, Company::class.java),
        )

        repository.save(
            SimpleNamedEntityData(
                id = "acme", name = "Acme", description = "A company",
                labels = setOf("Company"), properties = emptyMap(),
            )
        )
        repository.save(
            SimpleNamedEntityData(
                id = "alice", name = "Alice", description = "An engineer",
                labels = setOf("Person"), properties = emptyMap(),
            )
        )
        repository.mergeRelationship(
            RetrievableIdentifier("alice", "Person"),
            RetrievableIdentifier("acme", "Company"),
            RelationshipData("WORKS_FOR"),
        )

        val alice = repository.findTypedById("alice", Person::class.java)
        assertEquals("Acme", alice?.employer?.name)
    }

    @Test
    fun `an edge without a name is HAS_ and the property in upper snake case`() {
        assertEquals("HAS_EMPLOYER", deriveRelationshipName("employer"))
    }
}
