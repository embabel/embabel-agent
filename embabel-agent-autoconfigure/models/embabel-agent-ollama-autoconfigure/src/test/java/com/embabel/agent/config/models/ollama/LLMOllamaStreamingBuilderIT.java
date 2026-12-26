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
package com.embabel.agent.config.models.ollama;

import com.embabel.agent.api.common.Ai;
import com.embabel.agent.api.common.PromptRunner;
import com.embabel.agent.api.common.autonomy.Autonomy;
import com.embabel.agent.api.streaming.StreamingPromptRunnerBuilder;
import com.embabel.agent.autoconfigure.models.ollama.AgentOllamaAutoConfiguration;
import com.embabel.agent.spi.LlmService;
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent;
import com.embabel.agent.spi.loop.streaming.LlmMessageStreamer;
import com.embabel.agent.spi.loop.streaming.StreamingToolLoop;
import com.embabel.agent.spi.support.springai.SpringAiLlmService;
import com.embabel.chat.Message;
import com.embabel.chat.ToolResultMessage;
import com.embabel.chat.UserMessage;
import com.embabel.common.ai.model.LlmOptions;
import com.embabel.common.ai.model.Thinking;
import com.embabel.common.core.streaming.StreamingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Java integration test for Ollama streaming functionality using builder pattern.
 * Tests the Java equivalent of Kotlin's asStreaming() extension function.
 */
@SpringBootTest(
        properties = {
                "embabel.models.cheapest=qwen3:latest",
                "embabel.models.best=qwen3:latest",
                "embabel.models.default-llm=qwen3:latest",
                "spring.main.allow-bean-definition-overriding=true",

                // Streaming Infrastructure logging
                "logging.level.com.embabel.agent.spi.support.streaming.StreamingLlmOperationsImpl=TRACE",

                // Spring AI Debug Logging
                "logging.level.org.springframework.ai=DEBUG",
                "logging.level.org.springframework.ai.openai=TRACE",
                "logging.level.org.springframework.ai.chat=DEBUG",

                // Reactor Debug Logging
                "logging.level.reactor=DEBUG",
                "logging.level.reactor.core=TRACE",
                "logging.level.reactor.netty=DEBUG",

                // HTTP/WebClient Debug
                "logging.level.org.springframework.web.reactive=DEBUG",
                "logging.level.reactor.netty.http.client=TRACE",

                // OpenAI API Debug
                "logging.level.org.springframework.ai.openai.api=TRACE",

                // Complete HTTP tracing
                "logging.level.org.springframework.web.client.RestTemplate=DEBUG",
                "logging.level.org.apache.http=DEBUG",
                "logging.level.httpclient.wire=DEBUG"
        }
)
@ActiveProfiles("streaming-test")
@ConfigurationPropertiesScan(
        basePackages = {
                "com.embabel.agent",
                "com.embabel.example"
        }
)
@ComponentScan(
        basePackages = {
                "com.embabel.agent",
                "com.embabel.example"
        },
        excludeFilters = {
                @ComponentScan.Filter(
                        type = org.springframework.context.annotation.FilterType.REGEX,
                        pattern = ".*GlobalExceptionHandler.*"
                )
        }
)
@Import({AgentOllamaAutoConfiguration.class})
@EnabledIfEnvironmentVariable(named = "OLLAMA_BASE_URL", matches = ".+",
        disabledReason = "Integration test requires OLLAMA_BASE_URL")
class LLMOllamaStreamingBuilderIT {

    private static final Logger logger = LoggerFactory.getLogger(LLMOllamaStreamingBuilderIT.class);

    @Autowired
    private Autonomy autonomy;

    @Autowired
    private Ai ai;

    @Autowired
    private List<LlmService<?>> llms;

    /**
     * Simple data class for testing streaming object creation
     */
    static class MonthItem {
        private String name;

        private Short temperature;

        public MonthItem() {
        }

        public MonthItem(String name) {
            this.name = name;
        }

        public MonthItem(String name, Short temperature) {
            this.name = name;
            this.temperature = temperature;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public Short getTemperature() {
            return temperature;
        }

        public void setTemperature(Short temperature) {
            this.temperature = temperature;
        }
    }

    /**
     * Tool
     */
    static class Tooling {

        @Tool
        Short convertFromCelsiusToFahrenheit(Short inputTemp) {
            return (short) ((inputTemp * 2) +32);
        }
    }

    @Test
    void streamsNativeThinkingBeforeAndAfterToolExecution(
            @Value("${ollama.model:qwen3:latest}") String model,
            @Value("${ollama.streaming.timeout-seconds:150}") long timeoutSeconds) {
        LlmOptions options = LlmOptions.withModel(model)
                .withTemperature(0.0)
                .withThinking(Thinking.withTokenBudget(2048));
        LlmMessageStreamer delegate = llms.stream()
                .filter(llm -> model.equals(llm.getName()))
                .findFirst().orElseThrow().createMessageStreamer(options);
        List<String> order = new CopyOnWriteArrayList<>();
        StringBuilder answer = new StringBuilder();
        // Observe the typed events before the raw tool loop flattens them to strings.
        LlmMessageStreamer observer = new LlmMessageStreamer() {
            @Override
            public Flux<String> stream(List<? extends Message> messages,
                    List<? extends com.embabel.agent.api.tool.Tool> tools,
                    List<? extends com.embabel.agent.api.tool.callback.ToolCallInspector> inspectors) {
                return delegate.stream(messages, tools, inspectors);
            }

            @Override
            public Flux<LlmInferenceStreamEvent> streamInference(List<? extends Message> messages,
                    List<? extends com.embabel.agent.api.tool.Tool> tools) {
                boolean afterTool = messages.stream().filter(ToolResultMessage.class::isInstance)
                        .map(ToolResultMessage.class::cast)
                        .anyMatch(result -> !result.getToolCallId().isBlank());
                return delegate.streamInference(messages, tools).doOnNext(event -> {
                    if (event instanceof LlmInferenceStreamEvent.NativeThinking thinking && !thinking.getText().isBlank()) {
                        order.add(afterTool ? "after" : "before");
                    } else if (afterTool && event instanceof LlmInferenceStreamEvent.Content content) {
                        answer.append(content.getText());
                    }
                });
            }
        };
        var lookup = com.embabel.agent.api.tool.Tool.create("current_status", "Return the current system status", input -> {
            order.add("tool");
            return com.embabel.agent.api.tool.Tool.Result.text("GREEN");
        });
        var chunks = StreamingToolLoop.create(observer, new ObjectMapper())
                .execute(List.of(new UserMessage("Call current_status once and reply with its exact result only.")),
                        List.of(lookup))
                .collectList().block(Duration.ofSeconds(timeoutSeconds));

        assertNotNull(chunks);
        assertTrue(order.indexOf("before") >= 0 && order.indexOf("before") < order.indexOf("tool"), order.toString());
        assertTrue(order.indexOf("after") > order.indexOf("tool"), order.toString());
        assertTrue(answer.toString().contains("GREEN"), answer.toString());
    }

    @Test
    void realStreamingOllamaIntegrationWithReactiveCallbacks() {
        // Enable Reactor debugging
        reactor.util.Loggers.useVerboseConsoleLoggers();

        // Given: Use the existing streaming test LLM (configured as "best")
        PromptRunner runner = ai.withLlm("qwen3:latest")
                                .withToolObject(new Tooling());
        assertTrue(runner.supportsStreaming(), "Test LLM should support streaming");

        // When: Subscribe with real reactive callbacks using builder pattern
        List<String> receivedEvents = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> errorOccurred = new AtomicReference<>();
        AtomicBoolean completionCalled = new AtomicBoolean(false);

        String prompt = "What are exactly two the most hottest months in Florida and their respective highest temperatures";

        // Use StreamingPromptBuilder instead of Kotlin extension function
        Flux<StreamingEvent<MonthItem>> results = new StreamingPromptRunnerBuilder(runner)
                .streaming()
                .withPrompt(prompt)
                .createObjectStreamWithThinking(MonthItem.class);

        results
                .timeout(Duration.ofSeconds(150))
                .doOnSubscribe(subscription -> {
                    logger.info("Stream subscription started");
                })
                .doOnNext(event -> {
                    if (event.isThinking()) {
                        String content = event.getThinking();
                        receivedEvents.add("THINKING: " + content);
                        logger.info("Integration test received thinking: {}", content);
                    } else if (event.isObject()) {
                        MonthItem obj = event.getObject();
                        receivedEvents.add("OBJECT: " + obj.getName());
                        logger.info("Integration test received object: {}", obj.getName());
                    }
                })
                .doOnError(error -> {
                    errorOccurred.set(error);
                    logger.error("Integration test stream error: {}", error.getMessage());
                })
                .doOnComplete(() -> {
                    completionCalled.set(true);
                    logger.info("Integration test stream completed successfully");
                })
                .blockLast(Duration.ofSeconds(6000));

        // Then: Verify real integration streaming behavior
        assertNull(errorOccurred.get(), "Integration streaming should not produce errors");
        assertTrue(completionCalled.get(), "Integration stream should complete successfully");
        assertFalse(receivedEvents.isEmpty(), "Should receive object events");

        logger.info("Integration streaming test completed successfully with {} total events", receivedEvents.size());
    }

    @Test
    void rawTextStreamingOllamaIntegrationWithReactiveCallbacks() {
        // Enable Reactor debugging
        reactor.util.Loggers.useVerboseConsoleLoggers();

        // Given: Use the existing streaming test LLM (configured as "best")
        PromptRunner runner = ai.withLlm("qwen3:latest");
        assertTrue(runner.supportsStreaming(), "Test LLM should support streaming");

        // When: Subscribe with real reactive callbacks using builder pattern
        List<String> receivedTextChunks = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> errorOccurred = new AtomicReference<>();
        AtomicBoolean completionCalled = new AtomicBoolean(false);

        String prompt = "What is the highest building in Paris?";

        // Use StreamingPromptBuilder instead of Kotlin extension function
        Flux<String> results = new StreamingPromptRunnerBuilder(runner)
                .streaming()
                .withPrompt(prompt)
                .generateStream();

        // Subscribe with real reactive callbacks using builder pattern
        results
                .timeout(Duration.ofSeconds(150))
                .doOnSubscribe(subscription -> {
                    logger.info("Stream subscription started");
                })
                .doOnNext(content -> {
                    receivedTextChunks.add(content);
                    logger.info("Integration test received text chunk: {}", content);
                })
                .doOnError(error -> {
                    errorOccurred.set(error);
                    logger.error("Integration test stream error: {}", error.getMessage());
                })
                .doOnComplete(() -> {
                    completionCalled.set(true);
                    logger.info("Integration test stream completed successfully");
                })
                .blockLast(Duration.ofSeconds(6000));

        // Then: Verify real integration streaming behavior
        assertNull(errorOccurred.get(), "Integration streaming should not produce errors");
        assertTrue(completionCalled.get(), "Integration stream should complete successfully");
        assertFalse(receivedTextChunks.isEmpty(), "Should receive text chunks");

        logger.info("Integration streaming test completed successfully with {} total text chunks", receivedTextChunks.size());
    }

    @Test
    void testSpringOllamaStreamingDirectly() {
        reactor.util.Loggers.useVerboseConsoleLoggers();

        List<String> receivedEvents = new CopyOnWriteArrayList<>();

        try {
            // Get the raw Spring AI ChatModel directly
            SpringAiLlmService springAiLlm = llms.stream()
                    .filter(l -> "qwen3:latest".equals(l.getName()))
                    .filter(l -> l instanceof SpringAiLlmService)
                    .map(l -> (SpringAiLlmService) l)
                    .findFirst()
                    .orElseThrow(() -> new RuntimeException("LLM qwen3:latest not found"));

            org.springframework.ai.chat.model.ChatModel chatModel = springAiLlm.getModel();


            System.out.println("DEBUG: Testing raw Spring AI streaming...");

            // Test Spring AI streaming with minimal setup
            org.springframework.ai.chat.prompt.Prompt prompt =
                    new org.springframework.ai.chat.prompt.Prompt("Say hello");

            ((org.springframework.ai.chat.model.ChatModel) chatModel)
                    .stream(prompt)
                    .doOnNext(chatResponse -> {
                        receivedEvents.add( chatResponse.getResults().toString());
                        System.out.println("DEBUG: Got ChatResponse: " +
                                chatResponse.getResults().size() + " generations");
                    })
                    .map(chatResponse ->
                            "chunk-" + chatResponse.getResults()
                    )
                    .doOnNext(chunk ->
                            System.out.println("DEBUG: Received chunk: '" + chunk +
                                    "'")
                    )
                    .doOnSubscribe(subscription ->
                            System.out.println("DEBUG: Stream subscribed")
                    )
                    .timeout(Duration.ofSeconds(10))
                    .subscribe();
            //NOSONAR
            Thread.sleep(12000);

            assertFalse(receivedEvents.isEmpty());

        } catch (Exception e) {
            System.out.println("DEBUG: Test failed: " + e);
        }
    }


}
