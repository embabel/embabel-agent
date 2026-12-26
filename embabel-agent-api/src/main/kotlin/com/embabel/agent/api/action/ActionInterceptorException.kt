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
package com.embabel.agent.api.action

import com.embabel.agent.core.ActionException

/**
 * Thrown when an [ActionInterceptor] fails with an exception that is not already
 * non-retryable or a control flow signal. The original exception is the cause.
 *
 * Not retryable: the action's QoS retry does not run the action again, so a failing
 * `afterAction` never makes the action method run twice.
 */
class ActionInterceptorException(
    val actionName: String,
    cause: Throwable,
) : ActionException.Permanent(
    "Action interceptor failed for action '$actionName': ${cause.message}",
    cause,
)
