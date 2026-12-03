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
package com.embabel.agent.core.support

import com.embabel.agent.core.Budget
import com.embabel.agent.core.EmbeddingInvocation
import com.embabel.agent.core.Usage
import com.embabel.common.ai.model.EmbeddingServiceMetadata
import com.embabel.common.ai.model.PricingModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** Compiling is the main check: these source forms compiled against 1.5.4. */
class BudgetSourceCompatibilityTest {

    @Test
    fun `an unqualified constructor reference to Budget still compiles`() {
        val factory = ::Budget
        val budget = factory(1.0, 2, 3)
        assertEquals(1.0, budget.cost)
        assertEquals(2, budget.actions)
        assertEquals(3, budget.tokens)
        assertTrue(budget.costLimitSet)
    }

    @Test
    fun `an embedding invocation reports whether its cost is known`() {
        fun embedding(pricing: PricingModel?) = EmbeddingInvocation(
            EmbeddingServiceMetadata("embedding", "provider", pricingModel = pricing),
            Usage(10, 0, null),
            timestamp = Instant.now(),
            runningTime = Duration.ZERO,
        )
        assertTrue(embedding(PricingModel.ALL_YOU_CAN_EAT).costKnown)
        assertFalse(embedding(null).costKnown)
    }
}
