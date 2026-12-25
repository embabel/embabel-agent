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
import com.embabel.agent.api.tool.Tool;
import com.embabel.agent.spi.codemode.CodeModeToolFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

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

    private final CodeModeToolFactory factory = RecordingCodeModeTool::new;
    private final Reports reports = new Reports();

    @Test
    void annotatedMethodKeepsItsReceiver() {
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
        CodeModeTool codeMode = factory.create().withTool(tool, 2);
        // end::refund-tool[]

        var context = ((RecordingCodeModeTool) codeMode).getContext();
        assertSame(tool, context.getTools().get(0));
        assertEquals(2, context.getMaxCallsPerTool());
        assertEquals(Tool.Result.text("{\"centsByCustomer\":{\"Ada\":275}}"),
            context.getTools().get(0).call("{\"region\":\"west\"}"));
    }

    @Test
    void existingJavaConstructorsDefaultToOneCall() {
        assertEquals(1, new CodeModeContext().getMaxCallsPerTool());
        assertEquals(1, new CodeModeContext(List.of()).getMaxCallsPerTool());
        assertEquals(1, new CodeModeContext(List.of(), List.of()).getMaxCallsPerTool());
    }
}
