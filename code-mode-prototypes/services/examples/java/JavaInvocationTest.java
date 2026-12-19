package com.embabel.agent.codemode.prototype.services.examples;

import com.embabel.agent.api.annotation.AchievesGoal;
import com.embabel.agent.api.annotation.Action;
import com.embabel.agent.api.annotation.Agent;
import com.embabel.agent.api.annotation.CodeModeScope;
import com.embabel.agent.api.annotation.support.AgentMetadataReader;
import com.embabel.agent.api.codemode.Assessment;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.api.common.OperationContext;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms;
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead;
import com.embabel.agent.codemode.prototype.services.api.CodeModeWrite;
import com.embabel.agent.codemode.prototype.services.api.ProgrammingEnvironment;
import com.embabel.agent.codemode.prototype.services.api.ScriptParam;
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog;
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox;
import com.embabel.agent.core.ActionRetryPolicy;
import com.embabel.agent.core.ProcessOptions;
import com.embabel.agent.test.integration.IntegrationTestUtils;
import com.embabel.agent.test.integration.ScriptedLlmOperations;
import com.embabel.agent.codemode.prototype.services.environment.TestContexts;
import com.embabel.agent.spi.codemode.CodeModeRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.GenericApplicationContext;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

public class JavaInvocationTest {
    public record StockRequest(String text) {}
    public record StockReport(int available) {}

    public static class InventoryService {
        private int reserved;

        @CodeModeRead(description = "Units available for sale")
        public int available(@ScriptParam(name = "sku") String sku) {
            return "tea".equals(sku) ? 12 - reserved : 0;
        }

        @CodeModeRead public int incoming() { return 5; }

        @CodeModeWrite
        public int reserve(@ScriptParam(name = "sku") String sku) {
            reserved++;
            return available(sku);
        }

        public void restock() {
            fail("Restocking must stay private to the application");
        }
    }

    public static class Pricing {
        @CodeModeRead public int price() { return 100; }
    }

    @Agent(name = "stock", description = "Report current stock", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @CodeModeScope("inventoryService.available")
    public static class StockAgent {
        @Action
        @AchievesGoal(description = "Report the available units")
        public StockReport check(StockRequest request, OperationContext context) {
            return context.codeMode().createObject(request.text(), StockReport.class);
        }
    }

    @Test
    void agentScopeLimitsBothTheAuthorAndWorkerWithoutInvocationSelectors() {
        var model = new ScriptedLlmOperations().returnObject(new Draft("""
                function main(input) {
                  if (typeof inventoryService.incoming !== 'undefined') throw new Error('Unexpected sibling');
                  return {available: inventoryService.available('tea')};
                }
                """));
        try (var spring = new GenericApplicationContext()) {
            spring.registerBean(ProgrammingEnvironment.class, () -> new ProgrammingEnvironment(
                    new ServiceSandbox(new RhinoProvider()), ignored -> ServiceCatalog.of(new InventoryService())));
            spring.refresh();
            var agent = (com.embabel.agent.core.Agent) new AgentMetadataReader()
                    .createAgentMetadata(new StockAgent());
            var process = IntegrationTestUtils.dummyAgentPlatformWithContext(model, spring)
                    .createAgentProcessFrom(agent, ProcessOptions.DEFAULT, new StockRequest("Check tea stock"));

            assertEquals(new StockReport(12), process.run().resultOfType(StockReport.class));
        }
        assertEquals(1, model.getPromptsReceived().size());
        var prompt = model.getPromptsReceived().getFirst();
        assertTrue(prompt.contains("inventoryService.available"));
        assertFalse(prompt.contains("inventoryService.incoming"));
    }

    @Test
    void createsARecordUsingOnlyTheSelectedReadMethod() {
        var context = TestContexts.registered();
        var sandbox = new ServiceSandbox(new RhinoProvider());
        var inventoryService = new InventoryService();
        context.expectResponse(new Draft("""
                function main(input) {
                  if (typeof inventoryService.restock !== 'undefined') throw new Error('Unexpected write access');
                  return {available: inventoryService.available('tea')};
                }
                """));

        var report = ServicePrograms.using(context, sandbox)
                .withServices(inventoryService)
                .createObject("Check stock", StockReport.class);

        assertEquals(new StockReport(12), report);
        assertEquals(1, context.getLlmInvocations().size());
        var prompt = context.getLlmInvocations().getFirst().getPrompt();
        assertTrue(prompt.contains("inventoryService.available(sku: string) -> integer"));
        assertTrue(prompt.contains("Units available for sale"));
        assertFalse(prompt.contains("restock"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothSetupPathsRetainTheGrantAndAssessTheSelectedWrite(boolean registered) {
        var context = TestContexts.registered();
        var sandbox = new ServiceSandbox(new RhinoProvider());
        var inventory = new InventoryService();
        var pricing = new Pricing();
        var checks = new ArrayList<String>();
        Predicate<JsonNode> grant = args -> {
            var sku = args.path("sku").asString();
            checks.add(sku);
            return "tea".equals(sku);
        };
        var invocation = registered
                ? new ProgrammingEnvironment(sandbox, ignored -> ServiceCatalog.of(inventory, pricing)
                        .allowWrite("inventoryService.reserve", grant)).invocation(new CodeModeRequest(context))
                : ServicePrograms.using(context, sandbox).withServices(inventory, pricing)
                        .allowWrite("inventoryService.reserve", grant);
        context.expectResponse(new Draft("""
                function main(input) {
                  if (typeof pricing !== 'undefined') throw new Error('Unexpected service');
                  return inventoryService.reserve('tea');
                }
                """));

        var outcome = invocation.withServices(inventory)
                .run("Reserve one tea", Integer.class, (amount, calls) -> {
                    assertEquals(1, calls.size());
                    var call = calls.getFirst();
                    assertTrue(call.isWrite());
                    assertEquals("inventoryService.reserve", call.getOperation());
                    assertEquals("tea", call.getArguments().path("sku").asString());
                    assertEquals(call.getValue().asInt(), amount);
                    return new Assessment.Supported<>(amount);
                });

        assertEquals(Status.ACCEPTED, outcome.getStatus(), outcome.getGaps().toString());
        assertEquals(11, outcome.getValue());
        assertEquals(1, inventory.reserved);
        assertEquals(List.of("tea", "tea"), checks);
        var prompt = context.getLlmInvocations().getFirst().getPrompt();
        assertTrue(prompt.contains("WRITE inventoryService.reserve"));
        assertFalse(prompt.contains("pricing.price"));
    }

    @Test
    void exactOperationSelectionExcludesAnOtherwiseGrantedSiblingFromAnAssessedRun() {
        var context = TestContexts.registered();
        var inventory = new InventoryService();
        var environment = new ProgrammingEnvironment(new ServiceSandbox(new RhinoProvider()),
                ignored -> ServiceCatalog.of(inventory).allowWrite("inventoryService.reserve", args -> true));
        context.expectResponse(new Draft("""
                function main(input) {
                  if (typeof inventoryService.reserve !== 'undefined') throw new Error('Unexpected write');
                  return inventoryService.available('tea');
                }
                """));

        var outcome = environment.invocation(new CodeModeRequest(context))
                .withOperations("inventoryService.available")
                .run("Count tea", Integer.class, (amount, calls) -> {
                    assertEquals(1, calls.size());
                    assertFalse(calls.getFirst().isWrite());
                    return new Assessment.Supported<>(amount);
                });

        assertEquals(Status.ACCEPTED, outcome.getStatus(), outcome.getGaps().toString());
        assertEquals(12, outcome.getValue());
        assertFalse(context.getLlmInvocations().getFirst().getPrompt().contains("inventoryService.reserve"));
    }
}
