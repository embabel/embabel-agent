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
package com.embabel.agent.api.codemode

import com.embabel.agent.api.codemode.CodeModeOutcome.DenialPhase
import com.embabel.agent.api.codemode.CodeModeOutcome.Disposition
import com.embabel.agent.api.codemode.CodeModeOutcome.Receipt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory

class CodeModeOutcomeTest {

    @Test
    fun `only a known denial before invocation rules out a write`() {
        val before = Receipt("save", Disposition.DENIED, isWrite = true, denialPhase = DenialPhase.BEFORE_INVOCATION)
        assertFalse(before.writeMayHaveRun)
        for (phase in listOf(DenialPhase.AFTER_INVOCATION, DenialPhase.UNKNOWN, null)) {
            assertTrue(Receipt("save", Disposition.DENIED, isWrite = true, denialPhase = phase).writeMayHaveRun)
        }
        assertTrue(Receipt("save", Disposition.FAILED, isWrite = true).writeMayHaveRun)
        assertFalse(Receipt("read", Disposition.DENIED, isWrite = false).writeMayHaveRun)
        assertTrue(before.copy(denialPhase = null).writeMayHaveRun)
        assertTrue(before.copy(denialPhase = DenialPhase.AFTER_INVOCATION).writeMayHaveRun)
        assertThrows<IllegalArgumentException> { before.copy(disposition = Disposition.RELEASED) }
    }

    @Test
    fun `assessment evidence survives changes to the original and returned JSON`() {
        val arguments = JsonNodeFactory.instance.objectNode().put("region", "west")
        val value = JsonNodeFactory.instance.objectNode().put("cents", 275)
        val call = CodeModeAssessment.Call("refunds", arguments, value, isWrite = false)
        arguments.put("region", "east")
        value.put("cents", 0)
        (call.value as tools.jackson.databind.node.ObjectNode).put("cents", 1)
        assertEquals("west", call.arguments.path("region").asString())
        assertEquals(275, call.value.path("cents").asInt())
    }
}
