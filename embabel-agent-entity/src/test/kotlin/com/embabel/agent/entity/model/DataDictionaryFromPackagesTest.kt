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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DataDictionaryFromPackagesTest {

    @Test
    fun `blank packages give an empty dictionary`() {
        val dictionary = NamedEntity.dataDictionaryFromPackages("", "  ")

        assertEquals("NamedEntity", dictionary.name)
        assertTrue(dictionary.domainTypes.isEmpty())
    }

    @Test
    fun `scanning a package finds its NamedEntity classes and interfaces`() {
        val classes = NamedEntity.dataDictionaryFromPackages("com.embabel.agent.entity.model")
            .jvmTypes.map { it.clazz }.toSet()

        assertTrue(TestPerson::class.java in classes)
        assertTrue(TestOrganization::class.java in classes)
        assertTrue(Employee::class.java in classes, "interfaces are found too")
        assertTrue(SimpleNamedEntityData::class.java in classes)
        assertFalse(NamedEntity::class.java in classes)
        assertFalse(NamedEntityData::class.java in classes)
        assertFalse(DataDictionaryFromPackagesTest::class.java in classes)
    }

    @Test
    fun `a package with no classes gives an empty dictionary`() {
        assertTrue(NamedEntity.dataDictionaryFromPackages("com.embabel.no.such.pkg").jvmTypes.isEmpty())
    }
}
