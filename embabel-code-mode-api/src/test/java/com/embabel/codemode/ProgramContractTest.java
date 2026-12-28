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
package com.embabel.codemode;

import com.embabel.codemode.language.ServiceFunction;
import com.embabel.codemode.language.ServiceParameter;
import com.embabel.codemode.language.ServiceSchema;
import com.embabel.codemode.sandbox.Attempt;
import com.embabel.codemode.sandbox.AttemptHandle;
import com.embabel.codemode.sandbox.ProgramSource;
import com.embabel.codemode.sandbox.ValueEvaluator;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProgramContractTest {

    @Test
    void suppliedSourceRequiresLanguageContractAndText() {
        assertThrows(IllegalArgumentException.class, () -> new ProgramSource(" ", "report", "x"));
        assertThrows(IllegalArgumentException.class, () -> new ProgramSource("js", " ", "x"));
        assertThrows(IllegalArgumentException.class, () -> new ProgramSource("js", "report", " "));
    }

    @Test
    void providersCanPropagateInterruptionToJavaCallers() throws NoSuchMethodException {
        ValueEvaluator evaluator = (source, input) -> {
            throw new InterruptedException("Evaluation interrupted");
        };
        assertThrows(InterruptedException.class, () -> evaluator.evaluate("x", "{}"));
        assertEquals(List.of(InterruptedException.class),
            List.of(AttemptHandle.class.getMethod("await").getExceptionTypes()));
    }

    @Test
    void attemptsAndOperationsRequirePositiveLimits() {
        var timeout = Duration.ofSeconds(1);
        assertEquals(timeout, new Attempt("x", "{}", timeout, "js").getTimeout());
        for (int limit : List.of(-1, 0)) {
            assertThrows(IllegalArgumentException.class,
                () -> new Attempt("x", "{}", Duration.ofSeconds(limit), "js"));
            assertThrows(IllegalArgumentException.class,
                () -> new ServiceFunction("", "", "read", "", List.of(), "int", limit, false, ""));
        }
    }

    @Test
    void schemaCopiesOperationsAndParametersAndRejectsAmbiguousNames() {
        var region = new ServiceParameter("region", "string", "Sales region");
        var parameters = new ArrayList<>(List.of(region));
        var lookup = new ServiceFunction("reports", "", "refunds", "Refund totals",
            parameters, "RefundTotals", 2, false, "");
        var functions = new ArrayList<>(List.of(lookup));
        var schema = new ServiceSchema(functions, "Region", "Report");
        parameters.clear();
        functions.clear();

        var selected = schema.getFunctions().get(0);
        assertEquals("reports.refunds", selected.getOperation());
        assertEquals(List.of(region), selected.getParameters());
        assertThrows(IllegalArgumentException.class,
            () -> new ServiceSchema(List.of(lookup, selected), "Region", "Report"));
    }
}
