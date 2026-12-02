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
package com.embabel.agent.anthropic;

import com.anthropic.backends.Backend;
import com.anthropic.core.Timeout;
import com.anthropic.core.http.HttpClient;

import java.time.Duration;

final class WorkspaceAnthropicTransport {

    private WorkspaceAnthropicTransport() {
    }

    static HttpClient create(Backend backend, Timeout timeout) {
        var client = new okhttp3.OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                // Match the SDK transport's defaults for retries, HTTP/2 pings and timeouts.
                .retryOnConnectionFailure(false)
                .pingInterval(Duration.ofMinutes(1))
                .connectTimeout(timeout.connect())
                .readTimeout(timeout.read())
                .writeTimeout(timeout.write())
                .callTimeout(timeout.request())
                .build();
        client.dispatcher().setMaxRequestsPerHost(client.dispatcher().getMaxRequests());

        // Java can call the SDK's Kotlin-internal constructor. Keep the SDK's request,
        // streaming response and cancellation handling around the configured OkHttp client.
        return new com.anthropic.client.okhttp.OkHttpClient(client, backend);
    }
}
