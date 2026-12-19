package com.embabel.agent.codemode.prototype.services.examples;

import com.embabel.agent.api.annotation.AchievesGoal;
import com.embabel.agent.api.annotation.Action;
import com.embabel.agent.api.annotation.Agent;
import com.embabel.agent.api.annotation.CodeModeParam;
import com.embabel.agent.api.annotation.CodeModeRead;
import com.embabel.agent.api.annotation.CodeModeScope;
import com.embabel.agent.api.annotation.CodeModeService;
import com.embabel.agent.api.annotation.CodeModeWrite;
import com.embabel.agent.api.annotation.support.AgentMetadataReader;
import com.embabel.agent.api.codemode.Assessment;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.api.common.OperationContext;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms;
import com.embabel.agent.codemode.prototype.services.api.ProgrammingEnvironment;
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
        public int available(@CodeModeParam(name = "sku") String sku) {
            return "tea".equals(sku) ? 12 - reserved : 0;
        }

        @CodeModeRead public int incoming() { return 5; }

        @CodeModeWrite
        public int reserve(@CodeModeParam(name = "sku") String sku) {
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

    /** A narrow view that alone declares the stock lookup, so it can be selected without its siblings. */
    @CodeModeService(name = "inventoryService", description = "Inventory lookup")
    public interface InventoryLookup {
        @CodeModeRead(description = "Units available for sale")
        int available(@CodeModeParam(name = "sku") String sku);
    }

    public static class Warehouse implements InventoryLookup {
        private int reserved;

        @Override
        public int available(String sku) {
            return "tea".equals(sku) ? 12 - reserved : 0;
        }

        @CodeModeRead public int incoming() { return 5; }

        @CodeModeWrite
        public int reserve(@CodeModeParam(name = "sku") String sku) {
            reserved++;
            return available(sku);
        }
    }

    @Agent(name = "stock", description = "Report current stock", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @CodeModeScope(InventoryLookup.class)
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
                  if (typeof warehouse !== 'undefined') throw new Error('Unexpected sibling view');
                  return {available: inventoryService.available('tea')};
                }
                """));
        try (var spring = new GenericApplicationContext()) {
            spring.registerBean(ProgrammingEnvironment.class, () -> new ProgrammingEnvironment(
                    new ServiceSandbox(new RhinoProvider()), ignored -> ServiceCatalog.of(new Warehouse())));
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
        assertFalse(prompt.contains("warehouse."));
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
                        .allowWrite(InventoryService.class, grant)).invocation(new CodeModeRequest(context))
                : ServicePrograms.using(context, sandbox).withServices(inventory, pricing)
                        .allowWrite(InventoryService.class, grant);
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
        var warehouse = new Warehouse();
        var environment = new ProgrammingEnvironment(new ServiceSandbox(new RhinoProvider()),
                ignored -> ServiceCatalog.of(warehouse).allowWrite(Warehouse.class, args -> true));
        context.expectResponse(new Draft("""
                function main(input) {
                  if (typeof inventoryService.reserve !== 'undefined') throw new Error('Unexpected write');
                  if (typeof warehouse !== 'undefined') throw new Error('Unexpected sibling view');
                  return inventoryService.available('tea');
                }
                """));

        var outcome = environment.invocation(new CodeModeRequest(context))
                .withViews(InventoryLookup.class)
                .run("Count tea", Integer.class, (amount, calls) -> {
                    assertEquals(1, calls.size());
                    assertFalse(calls.getFirst().isWrite());
                    return new Assessment.Supported<>(amount);
                });

        assertEquals(Status.ACCEPTED, outcome.getStatus(), outcome.getGaps().toString());
        assertEquals(12, outcome.getValue());
        assertEquals(0, warehouse.reserved);
        var prompt = context.getLlmInvocations().getFirst().getPrompt();
        assertFalse(prompt.contains("inventoryService.reserve"));
        assertFalse(prompt.contains("warehouse."));
    }
}
