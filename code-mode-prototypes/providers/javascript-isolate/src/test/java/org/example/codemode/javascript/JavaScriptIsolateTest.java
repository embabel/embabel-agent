package org.example.codemode.javascript;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;

import java.util.concurrent.RejectedExecutionException;

import static org.example.codemode.javascript.JavaScriptIsolate.evaluate;
import static org.junit.jupiter.api.Assertions.*;

class JavaScriptIsolateTest {
    private static final String COUNT_BELOW_MEDIAN = """
            rows => {
                const counts = rows.map(row => row.count).sort((a, b) => a - b)
                if (counts.length === 0) return 0
                const m = Math.floor(counts.length / 2)
                const median = counts.length % 2 ? counts[m] : (counts[m - 1] + counts[m]) / 2
                return counts.filter(count => count < median).length
            }
            """;

    @Test void reusesOnlyTheSourceWithFreshInput() {
        assertEquals(1, evaluate(COUNT_BELOW_MEDIAN, """
                [{"count":4},{"count":1},{"count":6}]
                """));
        assertEquals(2, evaluate(COUNT_BELOW_MEDIAN, """
                [{"count":7},{"count":2},{"count":5},{"count":9}]
                """));
    }

    @Test void policyRejectsIncompatibleNativeAccessBeforeEvaluation() {
        var refusal = assertThrows(IllegalArgumentException.class, () -> {
            try (Context ignored = JavaScriptIsolate.builder().allowNativeAccess(true).build()) {
                fail("Unexpected configuration");
            }
        });
        assertTrue(refusal.getMessage().contains("UNTRUSTED"), refusal::getMessage);
    }

    @Test void exposesNoJavaInteropOrNodeProcess() {
        assertEquals(1, evaluate("""
                () => Number(typeof Java === "undefined" && typeof process === "undefined")
                """, "{}"));
    }

    @Test void refusesRequestsBeyondTheByteBudget() {
        assertThrows(IllegalArgumentException.class, () -> evaluate("x".repeat(4097), "{}"));
        assertThrows(IllegalArgumentException.class, () -> evaluate("() => 1", "é".repeat(4097)));
    }

    @Test void limitsStatementsAndReleasesTheSlot() {
        var limit = assertThrows(RejectedExecutionException.class, () ->
                evaluate("() => { let i = 0; while (i < 100000) i++; return i }", "null"));
        assertEquals("Guest resource limit exceeded", limit.getMessage());
        assertEquals(42, evaluate("n => n * 2", "21"));
    }

    @Test void refusesStandardOutput() {
        assertThrows(RejectedExecutionException.class, () ->
                evaluate("() => { print('hello'); return 1 }", "{}"));
    }

    @Test void declinesObjectsAndFractions() {
        assertThrows(IllegalArgumentException.class, () -> evaluate("x => x", "{}"));
        assertThrows(IllegalArgumentException.class, () -> evaluate("x => x", "1.25"));
    }

    @Test void keepsGuestMessagesInsideTheBoundary() {
        var failure = assertThrows(IllegalStateException.class, () ->
                evaluate("x => { throw new Error(x.message) }", "{\"message\":\"synthetic\"}"));
        assertEquals("JavaScript evaluation failed", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test void createsFreshGuestStateAndKeepsInputSeparate() {
        assertEquals(1, evaluate("x => { globalThis.marker = x; return 1 }", "7"));
        assertEquals(0, evaluate("() => Number('marker' in globalThis)", "null"));
        assertThrows(IllegalStateException.class, () -> evaluate("() => 1", "invalid JSON"));
    }
}
