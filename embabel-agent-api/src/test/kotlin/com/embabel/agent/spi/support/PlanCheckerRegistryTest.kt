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
package com.embabel.agent.spi.support

import com.embabel.agent.spi.support.planchecks.FirstPlanChecker
import com.embabel.agent.spi.support.planchecks.JavaNoRefundPlanChecker
import com.embabel.agent.spi.support.planchecks.NoRefundPlanChecker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PlanCheckerRegistryTest {

    private val fixtures = "com.embabel.agent.spi.support.planchecks"

    private fun checkerClasses(packages: String, failOnError: Boolean = false): List<Class<*>> =
        PlanCheckerRegistry(packages, failOnError).planCheckers.map { it.javaClass }

    @Test
    fun `no packages means nothing is scanned`() {
        assertTrue(checkerClasses("").isEmpty())
    }

    @Test
    fun `finds concrete plan checkers, Order first then by class name`() {
        assertEquals(
            listOf(FirstPlanChecker::class.java, JavaNoRefundPlanChecker::class.java, NoRefundPlanChecker::class.java),
            checkerClasses(fixtures),
        )
    }

    @Test
    fun `lists each checker once when packages overlap`() {
        assertEquals(3, checkerClasses(" $fixtures , $fixtures,${fixtures}.broken").size)
    }

    @Nested
    inner class CheckerWithoutNoArgConstructor {

        @Test
        fun `is skipped by default`() {
            assertTrue(checkerClasses("$fixtures.broken").isEmpty())
        }

        @Test
        fun `fails when fail-on-error is set`() {
            val e = assertThrows<IllegalStateException> {
                checkerClasses("$fixtures.broken", failOnError = true)
            }
            assertTrue(e.message!!.contains("ConfiguredPlanChecker"), e.message)
        }
    }
}
