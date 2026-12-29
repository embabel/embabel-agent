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

import com.embabel.agent.core.JvmType
import com.embabel.agent.data.Datum
import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.rag.model.Chunk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.net.URL
import java.util.jar.JarFile

/**
 * Where each class that left rag-core now loads from, on a classpath that asks only for rag-core.
 * The fundamental types are in embabel-agent-api under com.embabel.agent.{data,search,filter}, the
 * entity types in embabel-agent-entity under com.embabel.agent.entity, and ContentElement is in
 * rag-core. Each class loads from exactly one place, and none loads by its 1.5.x name.
 */
class MovedEntityClassesLoadTest {

    @ParameterizedTest
    @MethodSource("fundamentalClassNames")
    fun `fundamental class loads by its new name from embabel-agent-api`(name: String) {
        assertLoadsOnceFrom(apiCodeSource, name)
    }

    @ParameterizedTest
    @MethodSource("fundamentalClassNames")
    fun `fundamental class no longer loads by its rag name`(name: String) {
        assertNotLoadable(oldFundamentalName(name))
    }

    @ParameterizedTest
    @MethodSource("entityClassNames")
    fun `entity class loads by its new name from embabel-agent-entity`(name: String) {
        assertLoadsOnceFrom(entityCodeSource, name)
    }

    @ParameterizedTest
    @MethodSource("entityClassNames")
    fun `entity class no longer loads by its rag name`(name: String) {
        assertNotLoadable(name.replace("com.embabel.agent.entity.", "com.embabel.agent.rag."))
    }

    @Test
    fun `embabel-agent-entity holds no rag class`() {
        val classes = classNamesIn(entityCodeSource)

        assertTrue(classes.isNotEmpty())
        assertEquals(emptyList<String>(), classes.filter { it.startsWith("com.embabel.agent.rag.") })
    }

    @Test
    fun `embabel-agent-api names no rag or entity class`() {
        val references = classFilesIn(apiCodeSource)
            .flatMap { (name, bytes) ->
                val text = String(bytes, Charsets.ISO_8859_1)
                upwardPrefixes.filter { it in text }.map { "$name -> $it" }
            }

        assertEquals(listOf("${JvmType::class.java.name} -> com.embabel.agent.entity"), references)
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

    private fun assertNotLoadable(name: String) {
        assertThrows(ClassNotFoundException::class.java) { Class.forName(name, false, javaClass.classLoader) }
    }

    private fun classNamesIn(codeSource: URL): List<String> = classFilesIn(codeSource).map { it.first }

    private fun classFilesIn(codeSource: URL): List<Pair<String, ByteArray>> {
        val root = File(codeSource.toURI())
        val files = if (root.isDirectory) {
            root.walk().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath to it.readBytes() }.toList()
        } else {
            JarFile(root).use { jar ->
                jar.entries().toList().filter { !it.isDirectory }.map { it.name to jar.getInputStream(it).readBytes() }
            }
        }
        return files.filter { it.first.endsWith(".class") }
            .map { it.first.removeSuffix(".class").replace('/', '.') to it.second }
    }

    companion object {

        private val apiCodeSource = Datum::class.java.protectionDomain.codeSource.location

        private val entityCodeSource = NamedEntity::class.java.protectionDomain.codeSource.location

        private val ragCoreCodeSource = Chunk::class.java.protectionDomain.codeSource.location

        /**
         * How a class file names a rag or entity class: internal names in its constant pool, or
         * dotted names in its string constants.
         */
        private val upwardPrefixes = listOf(
            "com/embabel/agent/rag",
            "com/embabel/agent/entity",
            "com.embabel.agent.rag",
            "com.embabel.agent.entity",
        )

        private fun oldFundamentalName(name: String): String = when {
            name.startsWith("com.embabel.agent.filter.") -> name.replace("com.embabel.agent.filter.", "com.embabel.agent.rag.filter.")
            name.startsWith("com.embabel.agent.search.") -> name.replace("com.embabel.agent.search.", "com.embabel.agent.rag.service.")
            name.startsWith("com.embabel.agent.data.RetrievableIdentifier") ->
                name.replace("com.embabel.agent.data.", "com.embabel.agent.rag.service.")
            else -> name.replace("com.embabel.agent.data.", "com.embabel.agent.rag.model.")
        }

        @JvmStatic
        fun fundamentalClassNames(): List<String> = listOf(
            "com.embabel.agent.data.Datum",
            "com.embabel.agent.data.Embeddable",
            "com.embabel.agent.data.Embedded",
            "com.embabel.agent.data.Retrievable",
            "com.embabel.agent.data.RetrievableIdentifier",
            "com.embabel.agent.data.RetrievableIdentifier\$Companion",
            "com.embabel.agent.filter.EntityFilter",
            "com.embabel.agent.filter.EntityFilter\$Companion",
            "com.embabel.agent.filter.EntityFilter\$HasAnyLabel",
            "com.embabel.agent.search.CoreSearchOperations",
            "com.embabel.agent.search.FilteringTextSearch",
            "com.embabel.agent.search.FilteringVectorSearch",
            "com.embabel.agent.search.FinderOperations",
            "com.embabel.agent.search.SearchOperations",
            "com.embabel.agent.search.TextQueryMode",
            "com.embabel.agent.search.TextSearch",
            "com.embabel.agent.search.TypeRetrievalOperations",
            "com.embabel.agent.search.VectorSearch",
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
