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
package com.embabel.agent.codemode.prototype.sandbox.examples;

import com.embabel.agent.api.codemode.Assessment;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.api.CodeMode;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.api.Program;
import com.embabel.agent.codemode.prototype.sandbox.api.ProgramContract;
import com.embabel.agent.codemode.prototype.sandbox.api.Sandbox;
import com.embabel.agent.codemode.prototype.sandbox.api.Scope;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.usecases.RankedPlace;
import com.embabel.agent.codemode.prototype.usecases.TripRequest;
import com.embabel.agent.test.unit.FakeOperationContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaCodeModeTest {

    @Test
    void generatesARankingOnceAndReusesItForAnotherCity() {
        var context = FakeOperationContext.create();
        context.expectResponse(new Draft(Scripts.RANKING));
        var sandbox = new Sandbox(new RhinoProvider());
        var codeMode = new CodeMode(context, sandbox);
        var ghent = new TripRequest("Ghent", LocalDate.of(2027, 3, 14), List.of("tea", "books", "gardens"), 5);
        var first = codeMode.generateAndRun(Contracts.ranking(), "Rank only quiet places, nearest first.", ghent);
        assertEquals(Status.PARTIAL, first.getStatus());
        assertFalse(first.getGaps().isEmpty());
        assertEquals(List.of("ghent-1", "ghent-2", "ghent-4"),
                first.getValue().getPlaces().stream().map(RankedPlace::getPlaceId).toList());

        var antwerp = new TripRequest("Antwerp", LocalDate.of(2027, 4, 2), List.of("books", "gardens"), 2);
        var second = sandbox.run(Contracts.ranking(), first.getProgram(), antwerp);
        assertEquals(Status.ACCEPTED, second.getStatus());
        assertEquals(List.of("antwerp-1", "antwerp-3"),
                second.getValue().getPlaces().stream().map(RankedPlace::getPlaceId).toList());
        assertEquals(1, context.getLlmInvocations().size());
    }

    @Test
    void runsASuppliedAccessCheckWithoutAModel() {
        var sandbox = new Sandbox(new RhinoProvider());
        var contract = Contracts.access();
        var program = Program.supplied(contract, Scripts.ACCESS);
        var records = List.of("rec-1", "rec-2");
        var outcome = sandbox.run(contract, program, records);
        assertEquals(Status.ACCEPTED, outcome.getStatus());
        assertTrue(outcome.getValue().getComplete());
        assertEquals(records, outcome.getValue().getChecked());
    }

    @Test
    void acceptsAContractDeclaredEntirelyInJava() {
        var contract = new ProgramContract<Integer, Integer>(
                "double/1", "an integer", "twice the input", List.of(), number -> new Scope<Integer>() {
                    @Override
                    public Integer getInput() {
                        return number;
                    }

                    @Override
                    public Assessment<Integer> judge(JsonNode result) {
                        if (result.isInt() && result.asInt() == Math.multiplyExact(number, 2)) {
                            return new Assessment.Supported<>(result.asInt());
                        }
                        return new Assessment.Rejected<>("Expected twice the input");
                    }
                });
        var sandbox = new Sandbox(new RhinoProvider());
        var correct = Program.supplied(contract, "function main(n) { return 2 * n }");
        var wrong = Program.supplied(contract, "function main(n) { return n }");
        assertEquals(42, sandbox.run(contract, correct, 21).getValue());
        assertEquals(Status.REJECTED, sandbox.run(contract, wrong, 21).getStatus());
    }
}
