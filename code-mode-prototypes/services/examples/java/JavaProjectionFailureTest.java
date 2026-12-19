package com.embabel.agent.codemode.prototype.services.examples;

import com.embabel.agent.api.annotation.CodeModeParam;
import com.embabel.agent.api.annotation.CodeModeRead;
import com.embabel.agent.api.annotation.CodeModeWrite;
import com.embabel.agent.api.codemode.Assessment;
import com.embabel.agent.api.codemode.Disposition;
import com.embabel.agent.api.codemode.Receipt;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.api.*;
import com.embabel.agent.codemode.prototype.sandbox.spi.*;
import com.embabel.agent.codemode.prototype.services.api.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class JavaProjectionFailureTest {
    public record Counter(int revision) {
        public Counter {
            revision++;
        }
    }

    public record Quantity(String unit, double amount) {
        public Quantity {
            if (unit.isBlank()) unit = null;
            if (amount < 0) amount = Double.NaN;
            if ("broken".equals(unit)) throw new AssertionError("Constructor defect");
        }
    }

    public static class Ledger {
        int writes;
        @CodeModeRead public int size() { return writes; }
        @CodeModeWrite public int post(@CodeModeParam(name = "quantity") Quantity quantity) {
            return ++writes;
        }
    }

    private static class Provider implements SandboxProvider {
        int starts;
        String arguments;
        @Override public Profile getProfile() {
            return new Profile("fixture", Set.of(Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT));
        }
        @Override public AttemptHandle start(Attempt attempt, HostPort port) {
            starts++;
            return new AttemptHandle() {
                @Override public AttemptEnd await() {
                    if (arguments != null) port.call("ledger.post", arguments);
                    return new AttemptEnd.Returned("1");
                }
                @Override public void requestStop() {}
                @Override public void close() {}
            };
        }
    }

    private final Provider provider = new Provider();
    private final ServiceSandbox sandbox = new ServiceSandbox(provider);
    private final Ledger ledger = new Ledger();

    @Test
    void refusesInputBeforeLaunchWhenReconstructionChangesTheAssessmentData() {
        var env = new ServiceEnvironment<>(ServiceCatalog.of(), Counter.class, Integer.class)
                .withAssessment((input, value, calls) -> fail("Cannot assess a different input"));
        var outcome = sandbox.run(env, env.program("supplied"), new Counter(1));
        assertEquals(Status.REFUSED, outcome.getStatus());
        assertNull(outcome.getValue());
        assertTrue(outcome.getReceipts().isEmpty());
        assertEquals(0, provider.starts);
    }

    private Outcome<Integer> submit(String arguments) {
        provider.arguments = arguments;
        var catalog = ServiceCatalog.of(ledger).allowWrite(Ledger.class, args -> true);
        var env = new ServiceEnvironment<>(catalog, String.class, Integer.class)
                .withAssessment((input, value, calls) -> new Assessment.Supported<>(value));
        return sandbox.run(env, env.program("supplied"), "request");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"quantity\":{\"unit\":\"\",\"amount\":2}}",
            "{\"quantity\":{\"unit\":\"kg\",\"amount\":-1}}",
            "{\"quantity\":{\"unit\":\"kg\",\"amount\":9007199254740993.0}}"
    })
    void invalidComponentsProducedByAConstructorCannotReachTheWrite(String arguments) {
        var outcome = submit(arguments);
        assertEquals(0, ledger.writes);
        assertEquals(Status.REJECTED, outcome.getStatus());
        assertNull(outcome.getValue());
        assertEquals(List.of(new Receipt("ledger.post", Disposition.DENIED, true, false)), outcome.getReceipts());
        assertFalse(outcome.getWriteMayHaveRun());
    }

    @Test
    void anAbsentDecisionFromAConfiguredAssessmentCannotApproveAWrittenResult() {
        provider.arguments = "{\"quantity\":{\"unit\":\"kg\",\"amount\":2}}";
        var catalog = ServiceCatalog.of(ledger).allowWrite(Ledger.class, args -> true);
        var env = new ServiceEnvironment<>(catalog, String.class, Integer.class)
                .withAssessment((input, value, calls) -> null);
        var outcome = sandbox.run(env, env.program("supplied"), "request");
        assertEquals(1, ledger.writes);
        assertTrue(outcome.getWriteMayHaveRun());
        assertEquals(Status.FAILED, outcome.getStatus());
        assertNull(outcome.getValue());
    }

    @Test
    void aValidQuantityCanReachTheWrite() {
        var outcome = submit("{\"quantity\":{\"unit\":\"kg\",\"amount\":2}}");
        assertEquals(Status.ACCEPTED, outcome.getStatus());
        assertEquals(1, ledger.writes);
        assertTrue(outcome.getWriteMayHaveRun());
    }

    @Test
    void reflectionCannotTurnAnErrorIntoAnOrdinaryDenial() {
        var failure = assertThrows(AssertionError.class,
                () -> submit("{\"quantity\":{\"unit\":\"broken\",\"amount\":1}}"));
        assertEquals("Constructor defect", failure.getMessage());
        assertEquals(0, ledger.writes);
    }
}
