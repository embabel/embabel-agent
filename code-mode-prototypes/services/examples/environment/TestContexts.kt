package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.test.unit.DummyAgent
import com.embabel.agent.test.unit.FakeAction
import com.embabel.agent.test.unit.FakeOperationContext

/** The provider's policy tests need a real registration even when the author is scripted. */
object TestContexts {
    @JvmStatic
    fun registered(): FakeOperationContext {
        val action = FakeAction(name = "fixture")
        return FakeOperationContext(DummyAgent.copy(actions = listOf(action)), operation = action)
    }
}
