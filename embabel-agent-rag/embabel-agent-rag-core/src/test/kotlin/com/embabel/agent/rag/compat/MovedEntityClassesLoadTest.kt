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
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.DataInputStream
import java.io.File
import java.net.URL
import java.util.jar.JarFile

/**
 * Where each class that left rag-core now loads from, on a classpath that asks only for rag-core.
 * The fundamental types are in embabel-agent-data under com.embabel.agent.data, the entity types
 * in embabel-agent-entity under com.embabel.agent.entity, and ContentElement is in rag-core. Each
 * class loads from exactly one place, and none loads by an old name.
 */
class MovedEntityClassesLoadTest {

    @ParameterizedTest
    @MethodSource("dataClassNames")
    fun `data class loads by its new name from embabel-agent-data`(name: String) {
        assertLoadsOnceFrom(dataCodeSource, name)
    }

    @ParameterizedTest
    @MethodSource("oldDataClassNames")
    fun `data class no longer loads by an old name`(name: String, oldName: String) {
        assertNotLoadable(oldName)
    }

    @ParameterizedTest
    @MethodSource("entityClassNames")
    fun `entity class loads by its new name from embabel-agent-entity`(name: String) {
        assertLoadsOnceFrom(entityCodeSource, name)
    }

    @ParameterizedTest
    @MethodSource("oldEntityClassNames")
    fun `entity class no longer loads by an old name`(name: String, oldName: String) {
        assertNotLoadable(oldName)
    }

    @Test
    fun `embabel-agent-data names no api, entity or rag class`() {
        val upward = classNamesIn(apiCodeSource) + classNamesIn(entityCodeSource) + classNamesIn(ragCoreCodeSource)
        val references = classFilesIn(dataCodeSource).flatMap { (name, bytes) ->
            namedClasses(bytes)
                .filter { it in upward || (it.startsWith("com.embabel.agent.") && !it.startsWith("com.embabel.agent.data.")) }
                .map { "$name -> $it" }
        }

        val retrievable = classFilesIn(dataCodeSource).single { it.first == "com.embabel.agent.data.Retrievable" }.second
        assertTrue("com.embabel.common.core.types.HasInfoString" in namedClasses(retrievable))
        assertEquals(emptyList<String>(), references)
    }

    @Test
    fun `embabel-agent-data names no other embabel-agent package, not even in a string`() {
        val outsideData = Regex("com[./]embabel[./]agent[./](?!data[./])")
        val references = classFilesIn(dataCodeSource).flatMap { (name, bytes) ->
            outsideData.findAll(String(bytes, Charsets.ISO_8859_1)).map { "$name -> ${it.value}" }.toList()
        }

        assertEquals(emptyList<String>(), references)
    }

    @Test
    fun `embabel-agent-entity holds and names no rag class`() {
        val ragCore = classNamesIn(ragCoreCodeSource)
        val references = classFilesIn(entityCodeSource).flatMap { (name, bytes) ->
            namedClasses(bytes).filter { it in ragCore || it.startsWith("com.embabel.agent.rag.") }.map { "$name -> $it" }
        }

        assertTrue(classNamesIn(entityCodeSource).isNotEmpty())
        assertEquals(emptyList<String>(), classNamesIn(entityCodeSource).filter { it.startsWith("com.embabel.agent.rag.") })
        assertEquals(emptyList<String>(), references)
    }

    @Test
    fun `embabel-agent-entity names no rag package, not even in a string`() {
        val ragPrefixes = upwardPrefixes.filter { "rag" in it }
        val references = classFilesIn(entityCodeSource).flatMap { (name, bytes) ->
            val text = String(bytes, Charsets.ISO_8859_1)
            ragPrefixes.filter { it in text }.map { "$name -> $it" }
        }

        assertEquals(emptyList<String>(), references)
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
    fun `embabel-agent-api holds no data class`() {
        assertEquals(
            emptyList<String>(),
            classNamesIn(apiCodeSource).filter { it.startsWith("com.embabel.agent.data.") },
        )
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

    private fun classNamesIn(codeSource: URL): Set<String> = classFilesIn(codeSource).map { it.first }.toSet()

    private fun classFilesIn(codeSource: URL): List<Pair<String, ByteArray>> {
        val root = File(codeSource.toURI())
        val files = if (root.isDirectory) {
            root.walk().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath to it.readBytes() }.toList()
        } else {
            JarFile(root).use { jar ->
                jar.entries().toList().filter { !it.isDirectory }.map { it.name to jar.getInputStream(it).readBytes() }
            }
        }
        return files.filter { it.first.endsWith(".class") && !it.first.endsWith("module-info.class") }
            .map { it.first.removeSuffix(".class").replace('/', '.') to it.second }
    }

    /**
     * Every class a class file names in its constant pool: its CONSTANT_Class entries, and the
     * class names inside its descriptors and signatures (`Lcom/x/Y;`), which also cover Kotlin
     * metadata and annotations. Dotted names in plain string constants are not class references.
     */
    private fun namedClasses(bytes: ByteArray): Set<String> {
        val input = DataInputStream(bytes.inputStream())
        check(input.readInt() == 0xCAFEBABE.toInt())
        input.readUnsignedShort()
        input.readUnsignedShort()
        val count = input.readUnsignedShort()
        val utf8 = arrayOfNulls<String>(count)
        val classIndexes = mutableListOf<Int>()
        var index = 1
        while (index < count) {
            when (val tag = input.readUnsignedByte()) {
                1 -> utf8[index] = input.readUTF()
                7 -> classIndexes += input.readUnsignedShort()
                8, 16, 19, 20 -> input.readUnsignedShort()
                3, 4, 9, 10, 11, 12, 17, 18 -> input.readInt()
                15 -> {
                    input.readUnsignedByte()
                    input.readUnsignedShort()
                }
                5, 6 -> {
                    input.readLong()
                    index++
                }
                else -> error("Unknown constant pool tag $tag")
            }
            index++
        }
        val descriptorNames = utf8.filterNotNull().flatMap { value ->
            descriptorClass.findAll(value).map { it.groupValues[1] }.toList()
        }
        val classNames = classIndexes.mapNotNull { utf8[it] }.map { it.trimStart('[').removePrefix("L").removeSuffix(";") }
        return (descriptorNames + classNames).map { it.replace('/', '.') }.toSet()
    }

    companion object {

        private val dataCodeSource = Datum::class.java.protectionDomain.codeSource.location

        private val apiCodeSource = JvmType::class.java.protectionDomain.codeSource.location

        private val entityCodeSource = NamedEntity::class.java.protectionDomain.codeSource.location

        private val ragCoreCodeSource = Chunk::class.java.protectionDomain.codeSource.location

        private val descriptorClass = Regex("L([A-Za-z_$][\\w$]*(?:/[A-Za-z_$][\\w$]*)+);")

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

        /**
         * Each data class by its new name, with the names it had before: in rag-core (1.5.x) and,
         * for the filters and the intermediate homes, in embabel-agent-api.
         */
        private val dataClasses: Map<String, List<String>> = linkedMapOf(
            "com.embabel.agent.data.Datum" to listOf("com.embabel.agent.rag.model.Datum"),
            "com.embabel.agent.data.Retrievable" to listOf("com.embabel.agent.rag.model.Retrievable"),
            "com.embabel.agent.data.RetrievableIdentifier" to listOf("com.embabel.agent.rag.service.RetrievableIdentifier"),
            "com.embabel.agent.data.RetrievableIdentifier\$Companion" to
                listOf("com.embabel.agent.rag.service.RetrievableIdentifier\$Companion"),
            "com.embabel.agent.data.embedding.Embeddable" to
                listOf("com.embabel.agent.rag.model.Embeddable", "com.embabel.agent.data.Embeddable"),
            "com.embabel.agent.data.embedding.Embedded" to
                listOf("com.embabel.agent.rag.model.Embedded", "com.embabel.agent.data.Embedded"),
            "com.embabel.agent.data.filter.InMemoryPropertyFilter" to listOf("com.embabel.agent.filter.InMemoryPropertyFilter"),
            "com.embabel.agent.data.filter.ObjectFilter" to listOf("com.embabel.agent.filter.ObjectFilter"),
            "com.embabel.agent.data.filter.PropertyFilter" to listOf("com.embabel.agent.filter.PropertyFilter"),
            "com.embabel.agent.data.filter.PropertyFilter\$Companion" to listOf("com.embabel.agent.filter.PropertyFilter\$Companion"),
            "com.embabel.agent.data.filter.PropertyFilter\$Eq" to listOf("com.embabel.agent.filter.PropertyFilter\$Eq"),
            "com.embabel.agent.data.filter.LabelFilter" to
                listOf("com.embabel.agent.rag.filter.EntityFilter", "com.embabel.agent.filter.EntityFilter"),
            "com.embabel.agent.data.filter.LabelFilter\$Companion" to
                listOf("com.embabel.agent.rag.filter.EntityFilter\$Companion", "com.embabel.agent.filter.EntityFilter\$Companion"),
            "com.embabel.agent.data.filter.LabelFilter\$HasAnyLabel" to
                listOf("com.embabel.agent.rag.filter.EntityFilter\$HasAnyLabel", "com.embabel.agent.filter.EntityFilter\$HasAnyLabel"),
        ) + listOf(
            "CoreSearchOperations",
            "FilteringTextSearch",
            "FilteringVectorSearch",
            "FinderOperations",
            "SearchOperations",
            "TextQueryMode",
            "TextSearch",
            "TypeRetrievalOperations",
            "VectorSearch",
        ).associate {
            "com.embabel.agent.data.search.$it" to listOf("com.embabel.agent.rag.service.$it", "com.embabel.agent.search.$it")
        }

        /** Each entity class by its new name, with the names it had before. */
        private val entityClasses: Map<String, List<String>> = linkedMapOf(
            "com.embabel.agent.entity.filter.EntityPropertyFilter" to
                listOf("com.embabel.agent.rag.filter.InMemoryPropertyFilter", "com.embabel.agent.entity.filter.InMemoryPropertyFilter"),
            "com.embabel.agent.entity.filter.MatchesEntityFilterKt" to listOf("com.embabel.agent.rag.filter.EntityFilterKt"),
        ) + listOf(
            "model.NamedEntity",
            "model.NamedEntity\$Companion",
            "model.NamedEntityData",
            "model.NamedEntityData\$Companion",
            "model.NamedEntityInvocationHandler",
            "model.Relationship",
            "model.RelationshipDirection",
            "model.RelationshipKt",
            "model.RelationshipNavigator",
            "model.SimpleNamedEntityData",
            "service.NamedEntityDataRepository",
            "service.NativeFinder",
            "service.NativeFinder\$Companion",
            "service.NoOpNativeFinder",
            "service.RelationshipData",
            "service.support.ChainedNativeFinder",
            "service.support.InMemoryNamedEntityDataRepository",
        ).associate { "com.embabel.agent.entity.$it" to listOf("com.embabel.agent.rag.$it") }

        @JvmStatic
        fun dataClassNames(): List<String> = dataClasses.keys.toList()

        @JvmStatic
        fun oldDataClassNames(): List<Arguments> =
            dataClasses.flatMap { (name, oldNames) -> oldNames.map { Arguments.of(name, it) } }

        @JvmStatic
        fun entityClassNames(): List<String> = entityClasses.keys.toList()

        @JvmStatic
        fun oldEntityClassNames(): List<Arguments> =
            entityClasses.flatMap { (name, oldNames) -> oldNames.map { Arguments.of(name, it) } }
    }
}
