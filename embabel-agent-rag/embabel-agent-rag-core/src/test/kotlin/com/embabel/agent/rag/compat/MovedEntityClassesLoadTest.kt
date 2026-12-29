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

import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.rag.model.Chunk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.net.URL
import java.util.jar.JarFile

/**
 * Where each class that left rag-core for embabel-agent-entity now loads from, on a classpath that
 * asks only for rag-core. The fundamental types keep the names that jars compiled against rag-core
 * 1.5.6 and earlier use. The entity types live under com.embabel.agent.entity. ContentElement is
 * back in rag-core. Each class loads from exactly one place.
 */
class MovedEntityClassesLoadTest {

    @ParameterizedTest
    @MethodSource("fundamentalClassNames")
    fun `fundamental class loads by its original name from embabel-agent-entity`(name: String) {
        assertLoadsOnceFrom(entityCodeSource, name)
        assertNotEquals(ragCoreCodeSource, entityCodeSource)
    }

    @ParameterizedTest
    @MethodSource("entityClassNames")
    fun `entity class loads by its new name from embabel-agent-entity`(name: String) {
        assertLoadsOnceFrom(entityCodeSource, name)
    }

    @ParameterizedTest
    @MethodSource("entityClassNames")
    fun `entity class no longer loads by its rag name`(name: String) {
        val ragName = name.replace("com.embabel.agent.entity.", "com.embabel.agent.rag.")

        assertThrows(ClassNotFoundException::class.java) { Class.forName(ragName, false, javaClass.classLoader) }
    }

    @Test
    fun `embabel-agent-entity holds no rag class but the fundamental ones`() {
        val fundamentals = fundamentalClassNames().map { it.substringBefore('$') }.toSet()
        val ragClasses = classNamesIn(entityCodeSource.toURI().let(::File))
            .filter { it.startsWith("com.embabel.agent.rag.") }

        assertTrue(ragClasses.isNotEmpty())
        assertEquals(emptyList<String>(), ragClasses.filter { it.substringBefore('$') !in fundamentals })
    }

    @Test
    fun `ContentElement loads from rag-core`() {
        assertLoadsOnceFrom(ragCoreCodeSource, "com.embabel.agent.rag.model.ContentElement")
    }

    private fun assertLoadsOnceFrom(codeSource: URL, name: String) {
        val loader = javaClass.classLoader
        val clazz = Class.forName(name, false, loader)

        assertEquals(codeSource, clazz.protectionDomain.codeSource.location)
        assertEquals(1, loader.getResources(name.replace('.', '/') + ".class").toList().size)
    }

    private fun classNamesIn(root: File): List<String> {
        val paths = if (root.isDirectory) {
            root.walk().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
        } else {
            JarFile(root).use { jar -> jar.entries().toList().map { it.name } }
        }
        return paths.filter { it.endsWith(".class") }.map { it.removeSuffix(".class").replace('/', '.') }
    }

    companion object {

        private val entityCodeSource = NamedEntity::class.java.protectionDomain.codeSource.location

        private val ragCoreCodeSource = Chunk::class.java.protectionDomain.codeSource.location

        @JvmStatic
        fun fundamentalClassNames(): List<String> = listOf(
            "com.embabel.agent.rag.filter.EntityFilter",
            "com.embabel.agent.rag.filter.EntityFilter\$Companion",
            "com.embabel.agent.rag.filter.EntityFilter\$HasAnyLabel",
            "com.embabel.agent.rag.model.Datum",
            "com.embabel.agent.rag.model.Embeddable",
            "com.embabel.agent.rag.model.Embedded",
            "com.embabel.agent.rag.model.Retrievable",
            "com.embabel.agent.rag.service.CoreSearchOperations",
            "com.embabel.agent.rag.service.FilteringTextSearch",
            "com.embabel.agent.rag.service.FilteringVectorSearch",
            "com.embabel.agent.rag.service.FinderOperations",
            "com.embabel.agent.rag.service.RetrievableIdentifier",
            "com.embabel.agent.rag.service.RetrievableIdentifier\$Companion",
            "com.embabel.agent.rag.service.SearchOperations",
            "com.embabel.agent.rag.service.TextQueryMode",
            "com.embabel.agent.rag.service.TextSearch",
            "com.embabel.agent.rag.service.TypeRetrievalOperations",
            "com.embabel.agent.rag.service.VectorSearch",
        )

        @JvmStatic
        fun entityClassNames(): List<String> = listOf(
            "com.embabel.agent.entity.filter.InMemoryPropertyFilter",
            "com.embabel.agent.entity.filter.MatchesEntityFilterKt",
            "com.embabel.agent.entity.model.NamedEntity",
            "com.embabel.agent.entity.model.NamedEntity\$Companion",
            "com.embabel.agent.entity.model.NamedEntityData",
            "com.embabel.agent.entity.model.NamedEntityData\$Companion",
            "com.embabel.agent.entity.model.NamedEntityInvocationHandler",
            "com.embabel.agent.entity.model.Relationship",
            "com.embabel.agent.entity.model.RelationshipDirection",
            "com.embabel.agent.entity.model.RelationshipKt",
            "com.embabel.agent.entity.model.RelationshipNavigator",
            "com.embabel.agent.entity.model.SimpleNamedEntityData",
            "com.embabel.agent.entity.service.NamedEntityDataRepository",
            "com.embabel.agent.entity.service.NativeFinder",
            "com.embabel.agent.entity.service.NativeFinder\$Companion",
            "com.embabel.agent.entity.service.NoOpNativeFinder",
            "com.embabel.agent.entity.service.RelationshipData",
            "com.embabel.agent.entity.service.support.ChainedNativeFinder",
            "com.embabel.agent.entity.service.support.InMemoryNamedEntityDataRepository",
        )
    }
}
