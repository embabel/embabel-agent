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

    interface CatalogFind
    interface CatalogSearch
    interface CatalogRead

    /** Two views with the same simple name. Only the exact type may match. */
    object Primary {
        interface Catalog
    }

    object Shadow {
        interface Catalog
    }

    data class Draft(val text: String)
    data class Report(val text: String)

    @Agent(description = "Invalid method scope", scan = false)
    @CodeModeScope(CatalogFind::class, agents = ["support"])
    class WiderMethod {
        @Action @CodeModeScope(CatalogFind::class, agents = ["billing"])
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

    @Agent(description = "Same simple name, different view", scan = false)
    @CodeModeScope(Primary.Catalog::class)
    class ShadowMethod {
        @Action @CodeModeScope(Shadow.Catalog::class)
        @AchievesGoal(description = "Return a review")
        fun prepare(input: UserInput) = Draft(input.content)
    }

    @CodeModeScope(Primary.Catalog::class)
    interface PrimaryBound

    @Agent(description = "Inherited bound with a same simple name view", scan = false)
    @CodeModeScope(Shadow.Catalog::class)
    class ShadowInherited : PrimaryBound {
        @Action
        @AchievesGoal(description = "Return a review")
        fun prepare(input: UserInput) = Draft(input.content)
    }

    @Test
    fun `a view with the same simple name cannot substitute for the declared type`() {
        for (bean in listOf(ShadowMethod(), ShadowInherited())) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                AgentMetadataReader().createAgentMetadata(bean)
            }
            assertTrue(error.message.orEmpty().contains("exceeds"), error.message)
        }
        assertNotEquals(
            CodeModeSelection(setOf(Primary.Catalog::class.java)),
            CodeModeSelection(setOf(Shadow.Catalog::class.java)),
        )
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
        @CodeModeScope(CatalogSearch::class, agents = ["support"])
        fun prepare(input: UserInput) = Draft(input.content)
    }

    @Agent(name = "case-review", description = "Review a case", scan = false)
    @CodeModeScope(CatalogSearch::class, CatalogRead::class, actions = ["route"], agents = ["support", "billing"])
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
        assertEquals(setOf(CatalogSearch::class.java), prepare.serviceTypes)
        assertEquals(setOf("support"), prepare.agents)
        assertTrue(prepare.actions.isEmpty())

        val finish = requireNotNull(agent.actions.single { it.name == "registered-finish" }.codeModeScope)
        assertEquals(setOf(CatalogSearch::class.java, CatalogRead::class.java), finish.serviceTypes)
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
    @CodeModeScope(CatalogSearch::class, CatalogRead::class)
    class StateReview {
        @Action
        fun start(input: UserInput) = Pending(input.content)

        @State
        @CodeModeScope(CatalogRead::class)
        data class Pending(val text: String) {
            @Action
            @AchievesGoal(description = "Review the pending case")
            fun complete() = Report(text)
        }
    }

    @Test
    fun `state Actions narrow the parent agent scope`() {
        val agent = requireNotNull(AgentMetadataReader().createAgentMetadata(StateReview()))
        val actions = agent.actions.associate { it.shortName() to it.codeModeScope?.serviceTypes }
        assertEquals(setOf(CatalogSearch::class.java, CatalogRead::class.java), actions["start"])
        assertEquals(setOf(CatalogRead::class.java), actions["complete"])
    }

    @Agent(description = "Review a narrow request then return to the agent scope", scan = false)
    @CodeModeScope(CatalogSearch::class, CatalogRead::class)
    class ScopedEntry {
        @Action @CodeModeScope(CatalogSearch::class)
        fun start(input: UserInput) = SharedReview(input.content)
    }

    @Test
    fun `a method restriction applies only to that Action and cannot be rebound`() {
        val agent = requireNotNull(AgentMetadataReader().createAgentMetadata(ScopedEntry()))
        val start = agent.actions.single { it.shortName() == "start" }
        val finish = agent.actions.single { it.shortName() == "finish" }
        assertEquals(setOf(CatalogSearch::class.java), start.codeModeScope?.serviceTypes)
        assertEquals(setOf(CatalogSearch::class.java, CatalogRead::class.java), finish.codeModeScope?.serviceTypes)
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
    @CodeModeScope(CatalogRead::class, agents = ["support"])
    data class Initial(val text: String) {
        @Action fun submit() = SharedReview(text)
    }

    @State
    @CodeModeScope(CatalogRead::class, agents = ["support"])
    data class Escalated(val text: String) {
        @Action fun forward() = SharedReview(text)
    }

    @Agent(description = "Review via either route", scan = false)
    @CodeModeScope(CatalogSearch::class, CatalogRead::class, agents = ["support", "billing"])
    class TwoRoutes {
        @Action fun direct(input: UserInput) = Initial(input.content)
        @Action fun escalate(input: UserInput) = Escalated(input.content)
    }

    @Test
    fun `nested states inherit the narrower ceiling and equal paths and cycles converge`() {
        val agent = requireNotNull(AgentMetadataReader().createAgentMetadata(TwoRoutes()))
        for (name in listOf("finish", "revise")) {
            val scope = requireNotNull(agent.actions.single { it.shortName() == name }.codeModeScope)
            assertEquals(setOf(CatalogRead::class.java), scope.serviceTypes)
            assertEquals(setOf("support"), scope.agents)
        }
    }

    @State
    @CodeModeScope(CatalogRead::class, agents = ["billing"])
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
    @CodeModeScope(CatalogSearch::class)
    class WiderState {
        @Action
        fun start(input: UserInput) = Pending(input.content)

        @State
        data class Pending(val text: String) {
            @Action
            @CodeModeScope(CatalogRead::class)
            @AchievesGoal(description = "Review the pending case")
            fun complete() = Report(text)
        }
    }

    @Agent(description = "Misplaced scope", scan = false)
    class Misplaced {
        @CodeModeScope(CatalogRead::class)
        fun helper() = Unit

        @Action
        @AchievesGoal(description = "Review the case")
        fun finish(input: UserInput) = Report(input.content)
    }

    @Agent(description = "Empty scope", scan = false)
    class EmptyScope {
        @Action
        @CodeModeScope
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
        assertThrows(IllegalArgumentException::class.java) { reader.createAgentMetadata(EmptyScope()) }
    }

    @Test
    fun `selection takes immutable snapshots of every set`() {
        val types = mutableSetOf<Class<*>>(CatalogRead::class.java)
        val names = mutableSetOf("one")
        val scope = CodeModeSelection(types, names, names)
        types.add(CatalogFind::class.java)
        names.add("two")
        assertEquals(setOf(CatalogRead::class.java), scope.serviceTypes)
        assertThrows(UnsupportedOperationException::class.java) {
            (scope.serviceTypes as MutableSet<Class<*>>).add(CatalogFind::class.java)
        }
        for (copy in listOf(scope.actions, scope.agents)) {
            assertEquals(setOf("one"), copy)
            assertThrows(UnsupportedOperationException::class.java) { (copy as MutableSet<String>).add("two") }
        }
        assertEquals(setOf("one"), CodeModeSelection(emptySet(), agents = setOf("one")).agents)
        assertThrows(IllegalArgumentException::class.java) { CodeModeSelection(emptySet(), setOf(" ")) }
        assertThrows(IllegalArgumentException::class.java) { CodeModeSelection(emptySet()) }
        for (invalid in listOf(Int::class.javaPrimitiveType!!, Array<String>::class.java, CodeModeScope::class.java)) {
            assertThrows(IllegalArgumentException::class.java) { CodeModeSelection(setOf(invalid)) }
        }
    }
}
