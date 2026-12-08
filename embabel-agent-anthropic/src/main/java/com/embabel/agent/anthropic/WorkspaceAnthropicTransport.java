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
import com.anthropic.client.okhttp.OkHttpClient;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.Timeout;
import com.anthropic.core.http.HttpClient;
import com.anthropic.core.http.HttpRequest;
import com.anthropic.core.http.HttpResponse;

import java.util.concurrent.CompletableFuture;

/**
 * The SDK's own OkHttp transport, with redirects turned off for every call so that workspace
 * credentials are never sent to the endpoint a redirect names. The SDK applies the request
 * options' {@code followRedirects} to each call it makes, sync and async, and keeps its
 * own defaults for retries, HTTP/2 pings, timeouts and the per-host request limit.
 */
final class WorkspaceAnthropicTransport implements HttpClient {

    private final HttpClient delegate;

    private WorkspaceAnthropicTransport(HttpClient delegate) {
        this.delegate = delegate;
    }

    static HttpClient create(Backend backend, Timeout timeout) {
        return new WorkspaceAnthropicTransport(OkHttpClient.builder()
                .backend(backend)
                .timeout(timeout)
                .build());
    }

    @Override
    public HttpResponse execute(HttpRequest request, RequestOptions requestOptions) {
        return delegate.execute(request, withoutRedirects(requestOptions));
    }

    @Override
    public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions requestOptions) {
        return delegate.executeAsync(request, withoutRedirects(requestOptions));
    }

    @Override
    public void close() {
        delegate.close();
    }

    private static RequestOptions withoutRedirects(RequestOptions requestOptions) {
        return requestOptions.toBuilder().followRedirects(false).build();
    }
}
