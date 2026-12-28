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
package com.embabel.agent.config.models.openai;

import com.embabel.agent.api.annotation.LlmTool;
import com.embabel.agent.api.common.Ai;
import com.embabel.agent.api.tool.Tool;
import com.embabel.agent.api.tool.agentic.simple.SimpleAgenticTool;
import com.embabel.agent.autoconfigure.models.openai.AgentOpenAiAutoConfiguration;
import com.embabel.agent.spi.loop.MaxIterationsExceededException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Shows against a real model that the tool loop stops at the configured cap:
 * {@code embabel.agent.platform.toolloop.max-iterations} for a call that sets none,
 * {@code PromptRunner.withMaxToolIterations} for one call, and an agentic tool's
 * {@code withMaxIterations} for its own loop, which otherwise keeps the setting.
 * <p>
 * The tool never reports the job finished and the prompt says to keep checking,
 * so only the cap ends the loop.
 */
@SpringBootTest(
        properties = {
                "embabel.models.default-llm=gpt-6-luna",
                "embabel.agent.platform.toolloop.max-iterations=3",
                // One attempt: the data-binding retry would otherwise rerun a capped loop up to ten times.
                "embabel.agent.platform.llm-operations.data-binding.max-attempts=1",
                "spring.main.allow-bean-definition-overriding=true",
        }
)
@ConfigurationPropertiesScan(basePackages = {"com.embabel.agent", "com.embabel.example"})
@ComponentScan(
        basePackages = {"com.embabel.agent", "com.embabel.example"},
        excludeFilters = {
                @ComponentScan.Filter(
                        type = org.springframework.context.annotation.FilterType.REGEX,
                        pattern = ".*GlobalExceptionHandler.*"
                )
        }
)
@Import(AgentOpenAiAutoConfiguration.class)
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+",
        disabledReason = "Integration test requires OPENAI_API_KEY")
class ToolLoopMaxIterationsIT {

    private static final Logger logger = LoggerFactory.getLogger(ToolLoopMaxIterationsIT.class);

    private static final String PROMPT = """
            An export job is running. Call checkExportStatus, one call at a time, until it returns DONE.
            Do not answer and do not stop before it returns DONE.
            """;

    @Autowired
    private Ai ai;

    static class ExportStatusTool {
        final AtomicInteger calls = new AtomicInteger();

        @LlmTool(description = "Check whether the export job has finished. Returns PENDING until it has.")
        String checkExportStatus() {
            logger.info("checkExportStatus call {}", calls.incrementAndGet());
            return "PENDING: the export is still running, check again";
        }
    }

    private static MaxIterationsExceededException capException(Throwable thrown) {
        for (var t = thrown; t != null; t = t.getCause()) {
            if (t instanceof MaxIterationsExceededException e) {
                return e;
            }
        }
        return null;
    }

    @Test
    void maxIterationsSettingCapsACallThatSetsNoCap() {
        var tool = new ExportStatusTool();

        var runner = ai.withDefaultLlm().withToolObject(tool);

        var thrown = assertThrows(RuntimeException.class, () -> runner.generateText(PROMPT));

        var cap = capException(thrown);
        assertNotNull(cap, "expected MaxIterationsExceededException, got " + thrown);
        logger.info("setting: cap {} after {} tool calls", cap.getMaxIterations(), tool.calls.get());
        assertEquals(3, cap.getMaxIterations());
        assertEquals(3, tool.calls.get());
    }

    @Test
    void perCallCapOverridesTheSetting() {
        var tool = new ExportStatusTool();

        var runner = ai.withDefaultLlm().withToolObject(tool).withMaxToolIterations(2);

        var thrown = assertThrows(RuntimeException.class, () -> runner.generateText(PROMPT));

        var cap = capException(thrown);
        assertNotNull(cap, "expected MaxIterationsExceededException, got " + thrown);
        logger.info("per-call: cap {} after {} tool calls", cap.getMaxIterations(), tool.calls.get());
        assertEquals(2, cap.getMaxIterations());
        assertEquals(2, tool.calls.get());
    }

    /**
     * The first cap the agentic tool's own loop hit, and the status calls made by then.
     */
    private record NestedCap(int maxIterations, int statusCalls) {
    }

    private NestedCap runAgenticTool(SimpleAgenticTool watcher, ExportStatusTool tool) {
        // The platform hands a tool's exception to the outer model as a warning,
        // so record the nested loop's cap where the agentic tool throws it.
        var caps = new CopyOnWriteArrayList<MaxIterationsExceededException>();
        var callsAtFirstCap = new AtomicInteger(-1);
        var definition = watcher.getDefinition();
        var recordingWatcher = Tool.create(definition.getName(), definition.getDescription(), definition.getInputSchema(),
                input -> {
                    try {
                        return watcher.call(input);
                    } catch (MaxIterationsExceededException e) {
                        callsAtFirstCap.compareAndSet(-1, tool.calls.get());
                        caps.add(e);
                        throw e;
                    }
                });

        try {
            var answer = ai.withDefaultLlm().withTool(recordingWatcher)
                    .generateText("Call exportWatcher once to wait for the export job, then report what it said.");
            logger.info("agentic: outer call answered: {}", answer);
        } catch (RuntimeException e) {
            logger.info("agentic: outer call ended with {}", e.toString());
        }

        assertFalse(caps.isEmpty(), "expected the agentic tool's loop to hit its cap");
        logger.info("agentic: cap {} after {} status calls", caps.get(0).getMaxIterations(), callsAtFirstCap.get());
        return new NestedCap(caps.get(0).getMaxIterations(), callsAtFirstCap.get());
    }

    @Test
    void agenticToolCapOverridesTheSetting() {
        var tool = new ExportStatusTool();
        var watcher = new SimpleAgenticTool("exportWatcher", "Waits for the export job to finish")
                .withToolObject(tool)
                .withSystemPrompt(PROMPT)
                .withMaxIterations(2);

        var cap = runAgenticTool(watcher, tool);

        assertEquals(2, cap.maxIterations());
        assertEquals(2, cap.statusCalls());
    }

    @Test
    void agenticToolWithoutItsOwnCapUsesTheSetting() {
        var tool = new ExportStatusTool();
        var watcher = new SimpleAgenticTool("exportWatcher", "Waits for the export job to finish")
                .withToolObject(tool)
                .withSystemPrompt(PROMPT);

        var cap = runAgenticTool(watcher, tool);

        assertEquals(3, cap.maxIterations());
        assertEquals(3, cap.statusCalls());
    }
}
