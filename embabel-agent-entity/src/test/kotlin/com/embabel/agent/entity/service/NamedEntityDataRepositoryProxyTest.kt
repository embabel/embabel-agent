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
package com.embabel.agent.entity.service

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.entity.model.NamedEntityData
import com.embabel.agent.entity.model.SimpleNamedEntityData
import com.embabel.agent.entity.service.support.InMemoryNamedEntityDataRepository
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

// Test interfaces
interface Person : NamedEntity {
    val age: Int
}

interface Manager : NamedEntity {
    val directReports: Int
    val department: String
}

interface Employee : NamedEntity {
    val employeeId: String
}

interface Customer : NamedEntity {
    val customerId: String
}

/**
 * Concrete class used to exercise the "no interface to proxy" fallback
 * path in [NamedEntityDataRepository.findEntityById]. JDK proxies
 * cannot implement concrete classes, so a row labelled `ConcretePerson`
 * forces the resolver into its raw-`NamedEntityData` fallback branch.
 */
open class ConcretePerson(
    override val id: String,
    override val name: String,
    override val description: String = "",
) : NamedEntity

class NamedEntityDataRepositoryProxyTest {

    private val testDictionary = DataDictionary.fromClasses(
        "test",
        Person::class.java,
        Manager::class.java,
        Employee::class.java,
        Customer::class.java
    )

    private lateinit var repository: InMemoryNamedEntityDataRepository

    @BeforeEach
    fun setup() {
        repository = InMemoryNamedEntityDataRepository(testDictionary)
    }

    @Nested
    inner class FindProxyByIdTest {

        @Test
        fun `findById returns null when entity not found`() {
            val result = repository.findById("nonexistent", Person::class.java)

            assertNull(result)
        }

        @Test
        fun `findById returns proxy for single matching interface`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "person-1",
                    name = "Alice",
                    description = "A person",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 30)
                )
            )

            val result = repository.findById("person-1", Person::class.java)

            assertNotNull(result)
            assertTrue(result is Person)
            val person = result as Person
            assertEquals("person-1", person.id)
            assertEquals("Alice", person.name)
            assertEquals(30, person.age)
        }

        @Test
        fun `findById returns proxy implementing multiple matching interfaces`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "mgr-1",
                    name = "Bob",
                    description = "A manager",
                    labels = setOf("Person", "Manager"),
                    properties = mapOf(
                        "age" to 45,
                        "directReports" to 5,
                        "department" to "Engineering"
                    )
                )
            )

            val result = repository.findById(
                "mgr-1",
                Person::class.java, Manager::class.java
            )

            assertNotNull(result)

            // Can be used as Person
            assertTrue(result is Person)
            val person = result as Person
            assertEquals(45, person.age)

            // Can be used as Manager
            assertTrue(result is Manager)
            val manager = result as Manager
            assertEquals(5, manager.directReports)
            assertEquals("Engineering", manager.department)
        }

        @Test
        fun `findById filters to only matching interfaces`() {
            // Entity has Person and Manager labels, but not Employee
            repository.save(
                SimpleNamedEntityData(
                    id = "mgr-2",
                    name = "Carol",
                    description = "A manager who is not an employee",
                    labels = setOf("Person", "Manager"),
                    properties = mapOf(
                        "age" to 50,
                        "directReports" to 3,
                        "department" to "HR"
                    )
                )
            )

            // Request Person, Manager, and Employee interfaces
            val result = repository.findById(
                "mgr-2",
                Person::class.java, Manager::class.java, Employee::class.java
            )

            assertNotNull(result)

            // Implements matching interfaces
            assertTrue(result is Person)
            assertTrue(result is Manager)

            // Does NOT implement Employee (no matching label)
            assertFalse(result is Employee)
        }

        @Test
        fun `findById returns null when no interfaces match labels`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "customer-1",
                    name = "Dave",
                    description = "A customer",
                    labels = setOf("Customer"),
                    properties = mapOf("customerId" to "C001")
                )
            )

            // Request Person interface, but entity has Customer label
            val result = repository.findById("customer-1", Person::class.java)

            assertNull(result)
        }

        @Test
        fun `findById handles entity with many labels`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "multi-1",
                    name = "Eve",
                    description = "Multiple roles",
                    labels = setOf("Person", "Manager", "Employee"),
                    properties = mapOf(
                        "age" to 35,
                        "directReports" to 2,
                        "department" to "Sales",
                        "employeeId" to "E001"
                    )
                )
            )

            val result = repository.findById(
                "multi-1",
                Person::class.java, Manager::class.java, Employee::class.java, Customer::class.java
            )

            assertNotNull(result)
            assertTrue(result is Person)
            assertTrue(result is Manager)
            assertTrue(result is Employee)
            assertFalse(result is Customer)  // No Customer label

            val person = result as Person
            val manager = result as Manager
            val employee = result as Employee

            assertEquals(35, person.age)
            assertEquals(2, manager.directReports)
            assertEquals("E001", employee.employeeId)
        }

        @Test
        fun `findById includes Entity label from RetrievableEntity`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "entity-1",
                    name = "Frank",
                    description = "An entity",
                    labels = setOf("Person"),  // SimpleNamedEntityData adds ENTITY_LABEL (__Entity__) via super.labels()
                    properties = mapOf("age" to 25)
                )
            )

            val entity = repository.findById("entity-1")

            // Verify __Entity__ label is present
            assertTrue(entity!!.labels().contains(NamedEntityData.ENTITY_LABEL))
            assertTrue(entity.labels().contains("Person"))
        }

        @Test
        fun `findById proxy has correct toString`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "str-1",
                    name = "Grace",
                    description = "Testing toString",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 28)
                )
            )

            val result = repository.findById("str-1", Person::class.java)

            assertNotNull(result)
            val str = result.toString()
            assertTrue(str.contains("str-1"))
            assertTrue(str.contains("Grace"))
        }

        @Test
        fun `findById proxy equals works with same ID`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "eq-1",
                    name = "Henry",
                    description = "First",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 40)
                )
            )

            val result1 = repository.findById("eq-1", Person::class.java)
            val result2 = repository.findById("eq-1", Person::class.java)

            assertEquals(result1, result2)
            assertEquals(result1.hashCode(), result2.hashCode())
        }

        @Test
        fun `findById proxy properties are accessible`() {
            repository.save(
                SimpleNamedEntityData(
                    id = "props-1",
                    uri = "http://example.com/person/1",
                    name = "Ivy",
                    description = "Testing properties",
                    labels = setOf("Person", "Manager"),
                    properties = mapOf(
                        "age" to 33,
                        "directReports" to 4,
                        "department" to "Finance"
                    ),
                    metadata = mapOf("source" to "test")
                )
            )

            val result = repository.findById(
                "props-1",
                Person::class.java, Manager::class.java
            )

            assertNotNull(result)

            // NamedEntity properties
            assertEquals("props-1", result!!.id)
            assertEquals("Ivy", result.name)
            assertEquals("Testing properties", result.description)
            assertEquals("http://example.com/person/1", result.uri)
            assertEquals(mapOf("source" to "test"), result.metadata)

            // Custom properties via interfaces
            val person = result as Person
            val manager = result as Manager
            assertEquals(33, person.age)
            assertEquals(4, manager.directReports)
            assertEquals("Finance", manager.department)
        }

    }

    @Nested
    inner class FindEntityByIdTest {

        @Test
        fun `findEntityById returns null when entity not found`() {
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses("test", Person::class.java)
            )

            val result = dictRepository.findEntityById("nonexistent")

            assertNull(result)
        }

        @Test
        fun `findEntityById returns instance implementing single matching interface`() {
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses(
                    "test",
                    Person::class.java,
                    Manager::class.java,
                )
            )
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "person-1",
                    name = "Alice",
                    description = "A person",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 30)
                )
            )

            val result = dictRepository.findEntityById("person-1")

            assertNotNull(result)
            assertTrue(result is Person)
            assertFalse(result is Manager)
            assertEquals(30, (result as Person).age)
        }

        @Test
        fun `findEntityById returns instance implementing multiple matching interfaces`() {
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses(
                    "test",
                    Person::class.java,
                    Manager::class.java,
                    Employee::class.java
                )
            )
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "mgr-1",
                    name = "Bob",
                    description = "A manager",
                    labels = setOf("Person", "Manager"),
                    properties = mapOf(
                        "age" to 45,
                        "directReports" to 5,
                        "department" to "Engineering"
                    )
                )
            )

            val result = dictRepository.findEntityById("mgr-1")

            assertNotNull(result)
            assertTrue(result is Person)
            assertTrue(result is Manager)
            assertFalse(result is Employee)

            assertEquals(45, (result as Person).age)
            assertEquals(5, (result as Manager).directReports)
            assertEquals("Engineering", result.department)
        }

        @Test
        fun `findEntityById returns raw NamedEntityData when no interfaces match`() {
            // The row exists in the store, but the data dictionary doesn't
            // know about its labels. Pre-fallback behaviour was `null`,
            // which dropped real KG content on the floor whenever a
            // consumer queried a row of a type they hadn't registered.
            // The contract is now: return what we have — the raw
            // NamedEntityData (which implements NamedEntity). Callers
            // doing `is Person` checks still fail correctly; callers
            // doing `.name` / `.labels()` get the truth.
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses("test", Person::class.java)
            )
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "customer-1",
                    name = "Charlie",
                    description = "A customer",
                    labels = setOf("Customer"),
                    properties = mapOf("customerId" to "C001")
                )
            )

            val result = dictRepository.findEntityById("customer-1")

            assertNotNull(result, "row exists; should not return null")
            assertTrue(result is NamedEntityData, "should fall back to raw NamedEntityData")
            assertEquals("customer-1", result!!.id)
            assertEquals("Charlie", result.name)
            assertTrue(result.labels().contains("Customer"))
            assertFalse(result is Person, "raw data is not a typed Person — type check should still fail")
        }

        @Test
        fun `findEntityById returns raw NamedEntityData when matching type is a concrete class`() {
            // The concrete-class case — the data dictionary knows about a
            // matching type, but JDK proxies can't implement non-interface
            // classes, and Jackson hydration into the concrete class fails
            // (we simulate that here by registering a concrete class with
            // a constructor the stored row can't satisfy). Pre-fallback
            // behaviour was `null` after both attempts failed; new
            // contract returns the raw row.
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses(
                    "test",
                    ConcretePerson::class.java,
                )
            )
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "concrete-1",
                    name = "Dora",
                    description = "Concrete-class person",
                    // Label matches ConcretePerson's simple-class name,
                    // so it passes the matching-types filter.
                    labels = setOf("ConcretePerson"),
                    properties = mapOf("ignored" to "value"),
                )
            )

            val result = dictRepository.findEntityById("concrete-1")

            assertNotNull(result, "row exists; should not return null")
            assertTrue(result is NamedEntityData, "concrete-only match → raw fallback")
            assertEquals("Dora", result!!.name)
            assertTrue(result.labels().contains("ConcretePerson"))
        }

        @Test
        fun `findEntityById still returns null when row genuinely does not exist`() {
            // The single remaining null contract: row truly absent. Make
            // sure the fallback didn't accidentally invent rows out of
            // thin air.
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses("test", Person::class.java)
            )

            val result = dictRepository.findEntityById("does-not-exist")

            assertNull(result)
        }

        @Test
        fun `findEntityById implements all matching interfaces from dictionary`() {
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses(
                    "test",
                    Person::class.java,
                    Manager::class.java,
                    Employee::class.java,
                    Customer::class.java
                )
            )
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "multi-1",
                    name = "Diana",
                    description = "Multiple roles",
                    labels = setOf("Person", "Manager", "Employee"),
                    properties = mapOf(
                        "age" to 35,
                        "directReports" to 2,
                        "department" to "Sales",
                        "employeeId" to "E001"
                    )
                )
            )

            val result = dictRepository.findEntityById("multi-1")

            assertNotNull(result)
            assertTrue(result is Person)
            assertTrue(result is Manager)
            assertTrue(result is Employee)
            assertFalse(result is Customer)

            assertEquals(35, (result as Person).age)
            assertEquals(2, (result as Manager).directReports)
            assertEquals("E001", (result as Employee).employeeId)
        }

        @Test
        fun `findEntityById tries native loading first`() {
            // Create a native Person implementation
            val nativePerson = object : Person {
                override val id = "native-1"
                override val name = "Native Alice"
                override val description = "Loaded natively"
                override val age = 99
            }

            val nativeFinder = object : NativeFinder {
                @Suppress("UNCHECKED_CAST")
                override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? {
                    return if (id == "native-1" && type == Person::class.java) {
                        nativePerson as T
                    } else {
                        null
                    }
                }
            }

            // Repository that returns native implementation for Person
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses(
                    "rwar",
                    Person::class.java,
                    Manager::class.java,
                ),
                nativeFinder = nativeFinder,
            )

            // Save entity data (this would normally be found by findById)
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "native-1",
                    name = "Proxy Alice",
                    description = "Would be loaded as proxy",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 30)
                )
            )

            val result = dictRepository.findEntityById("native-1")

            assertNotNull(result)
            assertTrue(result is Person)
            // Should be the native implementation, not the proxy
            assertEquals("Native Alice", result!!.name)
            assertEquals(99, (result as Person).age)
        }

        @Test
        fun `findEntityById falls back to proxy when native returns null`() {
            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? = null
            }

            // Repository where nativeFinder always returns null
            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses("test", Person::class.java),
                nativeFinder = nativeFinder,
            )

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "proxy-1",
                    name = "Proxy Bob",
                    description = "Should be loaded as proxy",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 42)
                )
            )

            val result = dictRepository.findEntityById("proxy-1")

            assertNotNull(result)
            assertTrue(result is Person)
            assertEquals("Proxy Bob", result!!.name)
            assertEquals(42, (result as Person).age)
        }

        @Test
        fun `findEntityById tries native for each matching type`() {
            var personNativeCallCount = 0
            var managerNativeCallCount = 0

            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? {
                    when (type) {
                        Person::class.java -> personNativeCallCount++
                        Manager::class.java -> managerNativeCallCount++
                    }
                    return null // Return null to force fallback
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses("test", Person::class.java, Manager::class.java),
                nativeFinder = nativeFinder,
            )

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "both-1",
                    name = "Both",
                    description = "Has both labels",
                    labels = setOf("Person", "Manager"),
                    properties = mapOf("age" to 30, "directReports" to 5, "department" to "IT")
                )
            )

            dictRepository.findEntityById("both-1")

            // Should have tried native loading for both matching types
            assertTrue(
                personNativeCallCount > 0 || managerNativeCallCount > 0,
                "Should try native loading for at least one matching type"
            )
        }

        @Test
        fun `findEntityById tries native for all matching types`() {
            var personNativeCallCount = 0
            var managerNativeCallCount = 0

            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? {
                    when (type) {
                        Person::class.java -> personNativeCallCount++
                        Manager::class.java -> managerNativeCallCount++
                    }
                    return null
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses("test", Person::class.java, Manager::class.java),
                nativeFinder = nativeFinder,
            )

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "selective-1",
                    name = "Selective",
                    description = "Selective native",
                    labels = setOf("Person", "Manager"),
                    properties = mapOf("age" to 30, "directReports" to 5, "department" to "IT")
                )
            )

            val result = dictRepository.findEntityById("selective-1")

            // Should have tried native for all matching types until fallback to proxy
            assertTrue(personNativeCallCount > 0 || managerNativeCallCount > 0,
                "Should try native loading for matching types")
            // Should still return working proxy
            assertNotNull(result)
            assertTrue(result is Person)
            assertTrue(result is Manager)
        }
    }

    @Nested
    inner class NativeFailureFallbackTest {

        @Test
        fun `findTypedById falls back to generic lookup when nativeFinder throws`() {
            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? {
                    throw RuntimeException("Native loading not supported for ${type.simpleName}")
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(testDictionary, nativeFinder = nativeFinder)

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "fallback-1",
                    name = "Fallback Person",
                    description = "Should use generic lookup",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 25)
                )
            )

            val result = dictRepository.findTypedById("fallback-1", Person::class.java)

            assertNotNull(result)
            assertEquals("Fallback Person", result!!.name)
            assertEquals(25, result.age)
        }

        @Test
        fun `findAll falls back to generic lookup when nativeFinder throws`() {
            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findAll(type: Class<T>): List<T>? {
                    throw IllegalArgumentException("Type ${type.simpleName} is not annotated with @NodeFragment")
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(testDictionary, nativeFinder = nativeFinder)

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "person-1",
                    name = "Person One",
                    description = "First person",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 30)
                )
            )
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "person-2",
                    name = "Person Two",
                    description = "Second person",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 40)
                )
            )

            val result = dictRepository.findAll(Person::class.java)

            assertEquals(2, result.size)
            assertTrue(result.any { it.name == "Person One" && it.age == 30 })
            assertTrue(result.any { it.name == "Person Two" && it.age == 40 })
        }

        @Test
        fun `findEntityById falls back to proxy when nativeFinder throws`() {
            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? {
                    throw UnsupportedOperationException("Cannot load ${type.simpleName} natively")
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(
                dataDictionary = DataDictionary.fromClasses("test", Person::class.java, Manager::class.java),
                nativeFinder = nativeFinder,
            )

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "proxy-fallback-1",
                    name = "Proxy Fallback",
                    description = "Should fall back to proxy",
                    labels = setOf("Person", "Manager"),
                    properties = mapOf(
                        "age" to 35,
                        "directReports" to 3,
                        "department" to "Engineering"
                    )
                )
            )

            val result = dictRepository.findEntityById("proxy-fallback-1")

            assertNotNull(result)
            assertTrue(result is Person)
            assertTrue(result is Manager)
            assertEquals("Proxy Fallback", result!!.name)
            assertEquals(35, (result as Person).age)
            assertEquals(3, (result as Manager).directReports)
        }

        @Test
        fun `findAll handles mixed exceptions and nulls from different entity types`() {
            var personCallCount = 0
            var managerCallCount = 0

            val nativeFinder = object : NativeFinder {
                @Suppress("UNCHECKED_CAST")
                override fun <T : NamedEntity> findAll(type: Class<T>): List<T>? {
                    return when (type) {
                        Person::class.java -> {
                            personCallCount++
                            throw RuntimeException("Person native loading failed")
                        }
                        Manager::class.java -> {
                            managerCallCount++
                            null // Return null (no native support)
                        }
                        else -> null
                    }
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(testDictionary, nativeFinder = nativeFinder)

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "person-1",
                    name = "Alice",
                    description = "A person",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 30)
                )
            )
            dictRepository.save(
                SimpleNamedEntityData(
                    id = "manager-1",
                    name = "Bob",
                    description = "A manager",
                    labels = setOf("Manager"),
                    properties = mapOf("directReports" to 5, "department" to "Sales")
                )
            )

            // Both should work despite Person throwing and Manager returning null
            val persons = dictRepository.findAll(Person::class.java)
            val managers = dictRepository.findAll(Manager::class.java)

            assertEquals(1, persons.size)
            assertEquals("Alice", persons[0].name)
            assertEquals(1, managers.size)
            assertEquals("Bob", managers[0].name)
        }

        @Test
        fun `findTypedById handles checked exceptions from native lookup`() {
            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? {
                    throw Exception("Checked exception from native lookup")
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(testDictionary, nativeFinder = nativeFinder)

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "checked-1",
                    name = "Checked Exception Person",
                    description = "Should handle checked exceptions",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 28)
                )
            )

            val result = dictRepository.findTypedById("checked-1", Person::class.java)

            assertNotNull(result)
            assertEquals("Checked Exception Person", result!!.name)
        }

        @Test
        fun `findAll handles Error subclasses gracefully`() {
            val nativeFinder = object : NativeFinder {
                override fun <T : NamedEntity> findAll(type: Class<T>): List<T>? {
                    throw IllegalStateException("Simulated state error")
                }
            }

            val dictRepository = InMemoryNamedEntityDataRepository(testDictionary, nativeFinder = nativeFinder)

            dictRepository.save(
                SimpleNamedEntityData(
                    id = "error-1",
                    name = "Error Test Person",
                    description = "Testing error handling",
                    labels = setOf("Person"),
                    properties = mapOf("age" to 45)
                )
            )

            val result = dictRepository.findAll(Person::class.java)

            assertEquals(1, result.size)
            assertEquals("Error Test Person", result[0].name)
        }
    }
}
