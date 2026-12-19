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
package com.embabel.agent.api.codemode;

import com.embabel.agent.api.annotation.AchievesGoal;
import com.embabel.agent.api.annotation.Action;
import com.embabel.agent.api.annotation.Agent;
import com.embabel.agent.api.annotation.CodeModeScope;
import com.embabel.agent.api.annotation.support.AgentMetadataReader;
import com.embabel.agent.api.common.OperationContext;
import com.embabel.agent.core.ProcessOptions;
import com.embabel.agent.test.integration.IntegrationTestUtils;
import com.embabel.agent.test.integration.ScriptedLlmOperations;
import com.embabel.agent.test.unit.FakeOperationContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

public class OperationContextCodeModeJavaTest {
    public record Request(String text) {}
    public record Review(String decision) {}

    public interface InventoryLookup {}

    /** Same simple name as the approved view, but a different type. */
    public static class Shadow {
        public interface InventoryLookup {}
    }

    @Agent(description = "Review a request", scan = false)
    @CodeModeScope(InventoryLookup.class)
    public static class Reviewer {
        @Action
        @AchievesGoal(description = "Check the review")
        public Review review(Request request, OperationContext context) {
            var initial = context.codeMode().createObject(request.text(), Review.class);
            var checked = context.codeMode().run("Verify", Review.class, (candidate, calls) -> {
                assertEquals(initial, candidate);
                assertTrue(calls.isEmpty());
                return new Assessment.Supported<>(new Review("Checked " + candidate.decision()));
            });
            assertEquals(Status.ACCEPTED, checked.getStatus());
            return checked.getValue();
        }
    }

    @Agent(description = "Select a view with the same simple name", scan = false)
    @CodeModeScope(InventoryLookup.class)
    public static class ShadowReviewer {
        @Action
        @CodeModeScope(Shadow.InventoryLookup.class)
        @AchievesGoal(description = "Check the review")
        public Review review(Request request) {
            return new Review(request.text());
        }
    }

    @Test
    void javaScopeSelectsTheExactClassLiteral() {
        var agent = (com.embabel.agent.core.Agent) new AgentMetadataReader().createAgentMetadata(new Reviewer());
        var scope = agent.getActions().getFirst().getCodeModeScope();
        assertEquals(java.util.Set.of(InventoryLookup.class), scope.getServiceTypes());
        assertEquals(new CodeModeSelection(java.util.Set.of(InventoryLookup.class)), scope);
        assertNotEquals(new CodeModeSelection(java.util.Set.of(Shadow.InventoryLookup.class)), scope);
        var error = assertThrows(IllegalArgumentException.class,
                () -> new AgentMetadataReader().createAgentMetadata(new ShadowReviewer()));
        assertTrue(error.getMessage().contains("exceeds"), error.getMessage());
    }

    @Test
    void fakeContextCanRunTheRegisteredActionWithoutSpring() {
        var reviewer = new Reviewer();
        var agent = (com.embabel.agent.core.Agent) new AgentMetadataReader().createAgentMetadata(reviewer);
        var provider = new RecordingCodeModeProvider(new Review("approved"));
        var context = FakeOperationContext.withCodeMode(agent, agent.getActions().getFirst(), provider);
        assertEquals(new Review("Checked approved"), reviewer.review(new Request("Review this"), context));
        assertEquals(2, provider.getInvocations().size());
    }

    @Test
    void javaActionUsesClassTokenAndTwoArgumentAssessment() {
        var provider = new RecordingCodeModeProvider(new Review("approved"));
        try (var spring = new GenericApplicationContext()) {
            spring.getBeanFactory().registerSingleton("environment", provider);
            spring.refresh();
            var agent = (com.embabel.agent.core.Agent) new AgentMetadataReader().createAgentMetadata(new Reviewer());
            var platform = IntegrationTestUtils.dummyAgentPlatformWithContext(new ScriptedLlmOperations(), spring);
            var process = platform.createAgentProcessFrom(agent, ProcessOptions.DEFAULT, new Request("Review this"));
            assertEquals(new Review("Checked approved"), process.run().resultOfType(Review.class));
            assertEquals(2, provider.getInvocations().size());
            provider.getInvocations().forEach(call ->
                    assertSame(agent.getActions().getFirst().getCodeModeScope(), call.getSecond()));
        }
    }
}
