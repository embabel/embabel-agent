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
package com.embabel.agent.api.annotation.support

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.annotation.State
import com.embabel.agent.api.codemode.CodeModeSelection
import com.embabel.agent.domain.io.UserInput
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.ProxyFactory

class CodeModeScopeRegistrationTest {

    data class Draft(val text: String)
    data class Report(val text: String)

    @Agent(description = "Invalid method scope", scan = false)
    @CodeModeScope("catalog.find", agents = ["support"])
    class WiderMethod {
        @Action @CodeModeScope("catalog.find", agents = ["billing"])
        @AchievesGoal(description = "Return a review")
        fun prepare(input: UserInput) = Draft(input.content)
    }

    @Test
    fun `a method cannot add an agent to its enclosing declaration`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            AgentMetadataReader().createAgentMetadata(WiderMethod())
        }
        assertTrue(error.message.orEmpty().contains("exceeds"), error.message)
    }

    @Test
    fun `a method manager cannot silently discard the declared scope`() {
        val method = Reviewer::class.java.getDeclaredMethod("prepare", UserInput::class.java)
        val scopes = CodeModeScopes(Reviewer::class.java, listOf(method))
        val unsupported = com.embabel.agent.test.unit.FakeAction("unsupported")
        val error = assertThrows(IllegalArgumentException::class.java) { scopes.bind(method, unsupported) }
        assertTrue(error.message.orEmpty().contains("cannot bind"), error.message)
    }

    open class Reviewer {
        @Action
        @CodeModeScope("catalog.search", agents = ["support"])
        fun prepare(input: UserInput) = Draft(input.content)
    }

    @Agent(name = "case-review", description = "Review a case", scan = false)
    @CodeModeScope("catalog.search", "catalog.read", actions = ["route"], agents = ["support", "billing"])
    open class CaseReview : Reviewer() {
        @Action
        @AchievesGoal(description = "Complete the review")
        fun finish(draft: Draft) = Report(draft.text)
    }

    private fun reader(generator: MethodDefinedOperationNameGenerator): AgentMetadataReader =
        AgentMetadataReader(
            actionMethodManager = DefaultActionMethodManager(nameGenerator = generator),
            nameGenerator = generator,
        )

    @Test
    fun `custom names and a proxied inherited Action keep their own selections`() {
        val proxy = ProxyFactory(CaseReview()).apply { isProxyTargetClass = true }.proxy
        val reader = reader { _, method -> "registered-$method" }
        val agent = requireNotNull(reader.createAgentMetadata(proxy))
        val prepare = requireNotNull(agent.actions.single { it.name == "registered-prepare" }.codeModeScope)
        assertEquals(setOf("catalog.search"), prepare.operations)
        assertEquals(setOf("support"), prepare.agents)
        assertTrue(prepare.actions.isEmpty())

        val finish = requireNotNull(agent.actions.single { it.name == "registered-finish" }.codeModeScope)
        assertEquals(setOf("catalog.search", "catalog.read"), finish.operations)
        assertEquals(setOf("support", "billing"), finish.agents)
        assertEquals(setOf("route"), finish.actions)
    }

    @Test
    fun `ambiguous registered names fail even with distinct Java methods`() {
        val reader = reader { _, _ -> "same" }
        val error = assertThrows(IllegalArgumentException::class.java) { reader.createAgentMetadata(CaseReview()) }
        assertTrue(error.message.orEmpty().contains("Ambiguous code mode Action"))
    }

    @Agent(description = "Review via a state", scan = false)
    @CodeModeScope("catalog.search", "catalog.read")
    class StateReview {
        @Action
        fun start(input: UserInput) = Pending(input.content)

        @State
        @CodeModeScope("catalog.read")
        data class Pending(val text: String) {
            @Action
            @AchievesGoal(description = "Review the pending case")
            fun complete() = Report(text)
        }
    }

    @Test
    fun `state Actions narrow the parent agent scope`() {
        val agent = requireNotNull(AgentMetadataReader().createAgentMetadata(StateReview()))
        val actions = agent.actions.associate { it.shortName() to it.codeModeScope?.operations }
        assertEquals(setOf("catalog.search", "catalog.read"), actions["start"])
        assertEquals(setOf("catalog.read"), actions["complete"])
    }

    @Agent(description = "Review a narrow request then return to the agent scope", scan = false)
    @CodeModeScope("catalog.search", "catalog.read")
    class ScopedEntry {
        @Action @CodeModeScope("catalog.search")
        fun start(input: UserInput) = SharedReview(input.content)
    }

    @Test
    fun `a method restriction applies only to that Action and cannot be rebound`() {
        val agent = requireNotNull(AgentMetadataReader().createAgentMetadata(ScopedEntry()))
        val start = agent.actions.single { it.shortName() == "start" }
        val finish = agent.actions.single { it.shortName() == "finish" }
        assertEquals(setOf("catalog.search"), start.codeModeScope?.operations)
        assertEquals(setOf("catalog.search", "catalog.read"), finish.codeModeScope?.operations)
        val method = ScopedEntry::class.java.getDeclaredMethod("start", UserInput::class.java)
        val scopes = CodeModeScopes(ScopedEntry::class.java, listOf(method))
        val duplicate = assertThrows(IllegalStateException::class.java) { scopes.bind(method, start) }
        assertTrue(duplicate.message.orEmpty().contains("already registered"), duplicate.message)
    }

    @State
    data class SharedReview(val text: String) {
        @Action fun revise() = SharedReview(text.trim())

        @Action
        @AchievesGoal(description = "Finish the shared review")
        fun finish() = Report(text)
    }

    @State
    @CodeModeScope("catalog.read", agents = ["support"])
    data class Initial(val text: String) {
        @Action fun submit() = SharedReview(text)
    }

    @State
    @CodeModeScope("catalog.read", agents = ["support"])
    data class Escalated(val text: String) {
        @Action fun forward() = SharedReview(text)
    }

    @Agent(description = "Review via either route", scan = false)
    @CodeModeScope("catalog.search", "catalog.read", agents = ["support", "billing"])
    class TwoRoutes {
        @Action fun direct(input: UserInput) = Initial(input.content)
        @Action fun escalate(input: UserInput) = Escalated(input.content)
    }

    @Test
    fun `nested states inherit the narrower ceiling and equal paths and cycles converge`() {
        val agent = requireNotNull(AgentMetadataReader().createAgentMetadata(TwoRoutes()))
        for (name in listOf("finish", "revise")) {
            val scope = requireNotNull(agent.actions.single { it.shortName() == name }.codeModeScope)
            assertEquals(setOf("catalog.read"), scope.operations)
            assertEquals(setOf("support"), scope.agents)
        }
    }

    @State
    @CodeModeScope("catalog.read", agents = ["billing"])
    data class Billing(val text: String) {
        @Action fun submit() = SharedReview(text)
    }

    @Agent(description = "Conflicting metadata routes", scan = false)
    class MixedRoutes {
        @Action fun direct(input: UserInput) = Initial(input.content)
        @Action fun bill(input: UserInput) = Billing(input.content)
    }

    @Agent(description = "Scoped and unscoped routes", scan = false)
    class UnscopedRoute {
        @Action fun direct(input: UserInput) = Initial(input.content)
        @Action fun skip(input: UserInput) = SharedReview(input.content)
    }

    @Test
    fun `a shared state rejects conflicting paths including an unscoped path`() {
        for (bean in listOf(MixedRoutes(), UnscopedRoute())) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                AgentMetadataReader().createAgentMetadata(bean)
            }
            assertTrue(error.message.orEmpty().contains("Conflicting code mode scopes for shared state"))
        }
    }

    @Agent(description = "Review with an invalid state", scan = false)
    @CodeModeScope("catalog.search")
    class WiderState {
        @Action
        fun start(input: UserInput) = Pending(input.content)

        @State
        data class Pending(val text: String) {
            @Action
            @CodeModeScope("catalog.read")
            @AchievesGoal(description = "Review the pending case")
            fun complete() = Report(text)
        }
    }

    @Agent(description = "Misplaced scope", scan = false)
    class Misplaced {
        @CodeModeScope("catalog.read")
        fun helper() = Unit

        @Action
        @AchievesGoal(description = "Review the case")
        fun finish(input: UserInput) = Report(input.content)
    }

    @Test
    fun `invalid scopes fail before registration returns a runnable agent`() {
        val reader = AgentMetadataReader()
        val wider = assertThrows(IllegalArgumentException::class.java) { reader.createAgentMetadata(WiderState()) }
        assertTrue(wider.message.orEmpty().contains("exceeds"), wider.message)
        val misplaced = assertThrows(IllegalArgumentException::class.java) { reader.createAgentMetadata(Misplaced()) }
        assertTrue(misplaced.message.orEmpty().contains("requires a registered @Action"), misplaced.message)
    }

    @Test
    fun `selection takes immutable snapshots of every set`() {
        val source = mutableSetOf("one")
        val scope = CodeModeSelection(source, source, source)
        source.add("two")
        for (names in listOf(scope.operations, scope.actions, scope.agents)) {
            assertEquals(setOf("one"), names)
            assertThrows(UnsupportedOperationException::class.java) { (names as MutableSet<String>).add("two") }
        }
        assertThrows(IllegalArgumentException::class.java) { CodeModeSelection(setOf(" ")) }
        assertThrows(IllegalArgumentException::class.java) { CodeModeSelection(emptySet()) }
    }
}
