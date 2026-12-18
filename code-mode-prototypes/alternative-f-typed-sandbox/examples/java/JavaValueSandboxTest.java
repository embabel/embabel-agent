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
package com.embabel.agent.codemode.prototype.f.examples;

import com.embabel.agent.codemode.prototype.f.api.Assessment;
import com.embabel.agent.codemode.prototype.f.api.SandboxPolicy;
import com.embabel.agent.codemode.prototype.f.api.Status;
import com.embabel.agent.codemode.prototype.f.api.ValueProjection;
import com.embabel.agent.codemode.prototype.f.api.ValueSandbox;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JavaValueSandboxTest {
    @Test
    void missingProviderOutputIsDifferentFromJsonNull() {
        var missing = new ValueSandbox<Integer>((source, input) -> null, "stock/1", "Report stock",
                (input, candidate) -> fail("Missing output cannot be assessed"));
        var program = missing.program("stock");
        assertEquals(Status.FAILED, missing.run(program, "[]").getStatus());

        var unknown = new ValueSandbox<Integer>((source, input) -> "null", "stock/1", "Report stock",
                (input, candidate) -> candidate.isNull() ? new Assessment.Rejected<>("Stock unknown") : fail());
        assertEquals(Status.REJECTED, unknown.run(program, "[]").getStatus());
    }

    @Test
    void missingAssessmentOrTypedValueCannotBeAccepted() {
        var missing = new ValueSandbox<Integer>((source, input) -> "1", "stock/1", "Report stock",
                (input, candidate) -> null);
        var empty = new ValueSandbox<Integer>((source, input) -> "1", "stock/1", "Report stock",
                (input, candidate) -> new Assessment.Supported<>(null));
        var program = missing.program("stock");
        assertEquals(Status.FAILED, missing.run(program, "[1]").getStatus());
        assertEquals(Status.FAILED, empty.run(program, "[1]").getStatus());
    }

    @Test
    void reusesAReplenishmentRuleWithoutTreatingUnreportedStockAsZero() {
        var mapper = new JsonMapper();
        var allowed = new AtomicBoolean(true);
        var calls = new AtomicInteger();
        var stock = new ValueProjection("warehouse-counts/1", counts -> counts.isArray() && !counts.isEmpty()
                && counts.valueStream().allMatch(n -> n.isNull() || (n.isInt() && n.intValue() >= 0)));
        var sandbox = new ValueSandbox<Integer>((source, input) -> {
            calls.incrementAndGet();
            if (!source.equals("count empty")) throw new IllegalArgumentException();
            return Long.toString(mapper.readTree(input).valueStream()
                    .filter(n -> n.isInt() && n.intValue() == 0).count());
        }, "inventory/1", "Count warehouses reporting zero stock", stock, (counts, answer) -> {
            int empty = 0;
            int missing = 0;
            for (var count : counts) {
                if (count.isNull()) missing++;
                else if (count.intValue() == 0) empty++;
            }
            if (!answer.isInt() || answer.intValue() != empty) return new Assessment.Rejected<>("Wrong count");
            return new Assessment.Supported<>(empty, missing == 0 ? List.of() : List.of("Unreported: " + missing));
        }, new SandboxPolicy(128, 256, 0, boundary -> allowed.get()));

        var program = sandbox.program("count empty");
        var partial = sandbox.run(program, "[0,null,7,0]");
        assertEquals(Status.PARTIAL, partial.getStatus());
        assertEquals(2, partial.getValue());
        assertEquals(List.of("Unreported: 1"), partial.getGaps());
        assertEquals(Status.ACCEPTED, sandbox.run(program, "[8,0,4]").getStatus());
        assertEquals(Status.REFUSED, sandbox.run(program, "[0,-1]").getStatus());
        allowed.set(false);
        assertEquals(Status.REFUSED, sandbox.run(program, "[0,1]").getStatus());
        assertEquals(2, calls.get());
    }
}
