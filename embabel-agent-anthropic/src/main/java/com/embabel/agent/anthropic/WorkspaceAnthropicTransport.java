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
