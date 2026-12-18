package com.embabel.agent.codemode.prototype.g.examples;

import com.embabel.agent.codemode.prototype.f.api.Draft;
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.g.api.CodeMode;
import com.embabel.agent.codemode.prototype.g.api.CodeModeRead;
import com.embabel.agent.codemode.prototype.g.api.ScriptParam;
import com.embabel.agent.codemode.prototype.g.api.ServiceSandbox;
import com.embabel.agent.test.unit.FakeOperationContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class JavaInvocationTest {
    public record StockReport(int available) {}

    public static class InventoryService {
        @CodeModeRead(description = "Units available for sale")
        public int available(@ScriptParam(name = "sku") String sku) {
            return "tea".equals(sku) ? 12 : 0;
        }

        public void restock() {
            fail("Restocking must stay private to the application");
        }
    }

    @Test
    void createsARecordUsingOnlyTheSelectedReadMethod() {
        var context = FakeOperationContext.create();
        var sandbox = new ServiceSandbox(new RhinoProvider());
        var inventoryService = new InventoryService();
        context.expectResponse(new Draft("""
                function main(input) {
                  if (typeof inventoryService.restock !== 'undefined') throw new Error('Unexpected write access');
                  return {available: inventoryService.available('tea')};
                }
                """));

        var report = CodeMode.using(context, sandbox)
                .withServices(inventoryService)
                .createObject("Check stock", StockReport.class);

        assertEquals(new StockReport(12), report);
        assertEquals(1, context.getLlmInvocations().size());
        var prompt = context.getLlmInvocations().getFirst().getPrompt();
        assertTrue(prompt.contains("inventoryService.available(sku: string) -> integer"));
        assertTrue(prompt.contains("Units available for sale"));
        assertFalse(prompt.contains("restock"));
    }
}
