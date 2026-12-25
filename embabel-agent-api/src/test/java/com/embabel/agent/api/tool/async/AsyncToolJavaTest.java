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
package com.embabel.agent.api.tool.async;

import com.embabel.agent.api.tool.Tool;
import com.embabel.agent.spi.support.ExecutorAsyncer;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that the {@link AsyncTool} POC is usable from Java.
 */
class AsyncToolJavaTest {

    @Test
    void wrapsToolAndDeliversResultToListener() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        try {
            Tool slow = Tool.create("render_image", "Renders an image", input -> Tool.Result.text("rendered"));
            CompletableFuture<AsyncToolCompletion> done = new CompletableFuture<>();
            AsyncTool tool = new AsyncTool(slow, new ExecutorAsyncer(executor), done::complete);

            Tool.Result pending = tool.call("{}");

            assertTrue(((Tool.Result.Text) pending).getContent().contains("\"status\":\"pending\""));
            AsyncToolCompletion completion = done.get(5, TimeUnit.SECONDS);
            assertEquals("rendered", completion.getContent());
            assertEquals(new AsyncTool.AsyncToolResult.Success("rendered"), completion.getResult());
            assertTrue(completion.toUserMessage().getContent().contains(completion.getCallId()));
        } finally {
            executor.shutdownNow();
        }
    }
}
