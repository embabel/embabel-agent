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
package com.embabel.agent.rag.compat

import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.NamedEntity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Jars compiled against rag-core 1.5.6 and earlier name these classes in their bytecode. Each must
 * still load by that name from a classpath that asks only for rag-core, and come from exactly one
 * place: embabel-agent-entity, never a second copy in rag-core.
 */
class MovedEntityClassesLoadTest {

    @ParameterizedTest
    @MethodSource("movedClassNames")
    fun `moved class loads by its original name from embabel-agent-entity`(name: String) {
        val loader = javaClass.classLoader
        val clazz = Class.forName(name, false, loader)

        assertEquals(entityCodeSource, clazz.protectionDomain.codeSource.location)
        assertNotEquals(ragCoreCodeSource, entityCodeSource)
        assertEquals(1, loader.getResources(name.replace('.', '/') + ".class").toList().size)
    }

    @Test
    fun `ContentElement loads from rag-core`() {
        val name = "com.embabel.agent.rag.model.ContentElement"
        val loader = javaClass.classLoader

        assertEquals(ragCoreCodeSource, Class.forName(name, false, loader).protectionDomain.codeSource.location)
        assertEquals(1, loader.getResources(name.replace('.', '/') + ".class").toList().size)
    }

    companion object {

        private val entityCodeSource = NamedEntity::class.java.protectionDomain.codeSource.location

        private val ragCoreCodeSource = Chunk::class.java.protectionDomain.codeSource.location

        @JvmStatic
        fun movedClassNames(): List<String> = listOf(
            "com.embabel.agent.rag.filter.EntityFilter",
            "com.embabel.agent.rag.filter.EntityFilter\$Companion",
            "com.embabel.agent.rag.filter.EntityFilter\$HasAnyLabel",
            "com.embabel.agent.rag.filter.EntityFilterKt",
            "com.embabel.agent.rag.filter.InMemoryPropertyFilter",
            "com.embabel.agent.rag.model.Datum",
            "com.embabel.agent.rag.model.Embeddable",
            "com.embabel.agent.rag.model.Embedded",
            "com.embabel.agent.rag.model.NamedEntity",
            "com.embabel.agent.rag.model.NamedEntity\$Companion",
            "com.embabel.agent.rag.model.NamedEntityData",
            "com.embabel.agent.rag.model.NamedEntityData\$Companion",
            "com.embabel.agent.rag.model.NamedEntityInvocationHandler",
            "com.embabel.agent.rag.model.Relationship",
            "com.embabel.agent.rag.model.RelationshipDirection",
            "com.embabel.agent.rag.model.RelationshipKt",
            "com.embabel.agent.rag.model.RelationshipNavigator",
            "com.embabel.agent.rag.model.Retrievable",
            "com.embabel.agent.rag.model.SimpleNamedEntityData",
            "com.embabel.agent.rag.service.CoreSearchOperations",
            "com.embabel.agent.rag.service.FilteringTextSearch",
            "com.embabel.agent.rag.service.FilteringVectorSearch",
            "com.embabel.agent.rag.service.FinderOperations",
            "com.embabel.agent.rag.service.NamedEntityDataRepository",
            "com.embabel.agent.rag.service.NativeFinder",
            "com.embabel.agent.rag.service.NativeFinder\$Companion",
            "com.embabel.agent.rag.service.NoOpNativeFinder",
            "com.embabel.agent.rag.service.RelationshipData",
            "com.embabel.agent.rag.service.RetrievableIdentifier",
            "com.embabel.agent.rag.service.RetrievableIdentifier\$Companion",
            "com.embabel.agent.rag.service.SearchOperations",
            "com.embabel.agent.rag.service.TextQueryMode",
            "com.embabel.agent.rag.service.TextSearch",
            "com.embabel.agent.rag.service.TypeRetrievalOperations",
            "com.embabel.agent.rag.service.VectorSearch",
            "com.embabel.agent.rag.service.support.ChainedNativeFinder",
            "com.embabel.agent.rag.service.support.InMemoryNamedEntityDataRepository",
        )
    }
}
