package com.embabel.agent.codemode.prototype.services.examples;

import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.api.Control;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms;
import com.embabel.agent.codemode.prototype.services.api.CodeModeException;
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox;
import com.embabel.agent.test.unit.FakeOperationContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.support.JdbcTransactionManager;

import static org.junit.jupiter.api.Assertions.*;

class SpringControlSnapshotTest {
    @Test
    void lazyTransactionSelectionKeepsTheOriginalControlRequirements() {
        var context = FakeOperationContext.create();
        Control[] required = {Control.NO_NETWORK};
        var host = new SpringServiceSandbox(new RhinoProvider(), new JdbcTransactionManager(), required);
        required[0] = Control.HOST_CALLS_ONLY;

        var call = ServicePrograms.using(context, host)
                .withServices(new JavaInvocationTest.InventoryService())
                .transactional();
        var denied = assertThrows(CodeModeException.class, () -> call.createObject("Check stock", Integer.class));
        assertEquals(Status.REFUSED, denied.getOutcome().getStatus());
        assertTrue(context.getLlmInvocations().isEmpty());
    }
}
