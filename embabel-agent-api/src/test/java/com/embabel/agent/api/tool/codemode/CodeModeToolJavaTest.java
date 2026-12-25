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
package com.embabel.agent.api.tool.codemode;

import com.embabel.agent.api.annotation.CodeModeFunction;
import com.embabel.agent.api.common.OperationContext;
import com.embabel.agent.api.tool.Tool;
import com.embabel.agent.domain.io.UserInput;
import com.embabel.agent.spi.codemode.CodeModeToolFactory;
import com.embabel.agent.test.unit.FakeOperationContext;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodeModeToolJavaTest {

    record RefundQuery(String region) {}
    record RefundTotals(Map<String, Long> centsByCustomer) {}

    static class Reports {
        public RefundTotals refunds(String region) {
            assertEquals("west", region);
            return new RefundTotals(Map.of("Ada", 275L));
        }
    }

    record AnnotatedReports(Reports reports) {
        // tag::refund-method[]
        @CodeModeFunction(description = "Paid-order refunds by customer, in cents", readOnly = true, maxCalls = 2)
        public RefundTotals refunds(
                @CodeModeFunction.Param(description = "Sales region", name = "region") String region) {
            return reports.refunds(region);
        }
        // end::refund-method[]
    }

    interface GuidedLookup {
        @CodeModeFunction(readOnly = true, resultDescription = "Amounts are in cents")
        RefundTotals refunds();
    }

    private final CodeModeToolFactory factory = RecordingCodeModeTool::new;
    private final Reports reports = new Reports();

    @Test
    void annotatedMethodKeepsItsReceiver() throws NoSuchMethodException {
        var guidance = GuidedLookup.class.getMethod("refunds").getAnnotation(CodeModeFunction.class);
        assertEquals("Amounts are in cents", guidance.resultDescription());

        var annotatedReports = new AnnotatedReports(reports);
        // tag::refund-object[]
        CodeModeTool codeMode = factory.create().withToolObject(annotatedReports);
        // end::refund-object[]

        var context = ((RecordingCodeModeTool) codeMode).getContext();
        assertSame(annotatedReports, context.getToolObjects().get(0).getObjects().get(0));
    }

    @Test
    void ordinaryMethodAdaptsToATypedToolWithAnExplicitCallLimit() {
        // tag::refund-tool[]
        Tool tool = Tool.fromFunction(
            "refunds", "Paid-order refunds by customer, in cents",
            RefundQuery.class, RefundTotals.class,
            query -> reports.refunds(query.region())
        );
        CodeModeTool codeMode = CodeModeTool.of(factory, List.of(tool), 2);
        // end::refund-tool[]

        var context = ((RecordingCodeModeTool) codeMode).getContext();
        assertSame(tool, context.getTools().get(0));
        assertEquals(2, context.getMaxCallsPerTool());
        assertEquals(Tool.Result.text("{\"centsByCustomer\":{\"Ada\":275}}"),
            context.getTools().get(0).call("{\"region\":\"west\"}"));
    }

    record Report(String customer) {}

    private Report investigate(OperationContext context, CodeModeTool codeMode,
                               Tool customerLookup, Tool policySearch, UserInput request) {
        // tag::refund-prompt[]
        CodeModeTool ranking = codeMode.withTool(customerLookup, 3);
        return context.promptRunner()
            .withTool(ranking)
            .withTool(policySearch)
            .createObject(request.getContent(), Report.class);
        // end::refund-prompt[]
    }

    @Test
    void promptOffersOnlyTheCompositeAndTheSeparatePolicyTool() {
        var context = FakeOperationContext.create();
        context.expectResponse(new Report("Ada"));
        Tool customer = Tool.fromFunction("customerLookup", "Look up tier",
            String.class, String.class, id -> "Gold");
        Tool policy = Tool.fromFunction("policySearch", "Find policy",
            String.class, String.class, term -> "Refunds");
        var codeMode = factory.create().withToolObject(new AnnotatedReports(reports));

        var report = investigate(context, codeMode, customer, policy, new UserInput("Rank refunds"));

        assertEquals(new Report("Ada"), report);
        var offered = context.getLlmInvocations().get(0).getInteraction().getTools();
        assertEquals(List.of("code_mode", "policySearch"),
            offered.stream().map(tool -> tool.getDefinition().getName()).toList());
    }

    @Test
    void existingJavaConstructorsDefaultToOneCall() {
        assertEquals(1, new CodeModeContext().getMaxCallsPerTool());
        assertEquals(1, new CodeModeContext(List.of()).getMaxCallsPerTool());
        assertEquals(1, new CodeModeContext(List.of(), List.of()).getMaxCallsPerTool());
    }

    @Test
    void ofWithTwoArgumentsUsesOneCallAndKeepsIdentity() {
        Tool tool = Tool.fromFunction("refunds", "Refunds", String.class, String.class, x -> x);
        var codeMode = (RecordingCodeModeTool) CodeModeTool.of(factory, List.of(tool));
        assertSame(tool, codeMode.getContext().getTools().get(0));
        assertEquals(1, codeMode.getContext().getMaxCallsPerTool());
        assertTrue(codeMode.getInnerTools().isEmpty());
    }

    @Test
    void ofCopiesTheListAndRejectsNonpositiveLimitsBeforeTheFactory() {
        Tool tool = Tool.fromFunction("refunds", "Refunds", String.class, String.class, x -> x);
        var tools = new ArrayList<>(List.of(tool));
        var codeMode = (RecordingCodeModeTool) CodeModeTool.of(factory, tools, 3);
        tools.clear();
        assertSame(tool, codeMode.getContext().getTools().get(0));

        var invoked = new boolean[1];
        CodeModeToolFactory counting = context -> {
            invoked[0] = true;
            return new RecordingCodeModeTool(context);
        };
        assertThrows(IllegalArgumentException.class, () -> CodeModeTool.of(counting, List.of(tool), 0));
        assertFalse(invoked[0]);
    }

    @Test
    void ofComposesWithAnnotatedObjects() {
        Tool tool = Tool.fromFunction("lookup", "Refunds", String.class, String.class, x -> x);
        var receiver = new AnnotatedReports(reports);
        var codeMode = (RecordingCodeModeTool) CodeModeTool.of(factory, List.of(tool), 2).withToolObject(receiver);
        assertEquals(2, codeMode.getContributions().size());
        assertSame(tool, codeMode.getContributions().get(0).getTools().get(0));
        assertSame(receiver, codeMode.getContext().getToolObjects().get(0).getObjects().get(0));
    }
}
