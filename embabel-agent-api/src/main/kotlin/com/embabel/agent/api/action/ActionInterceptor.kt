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

import com.embabel.agent.core.Action

/**
 * Called before and after an action runs.
 *
 * Interceptors only observe in this version: they can't change the inputs or the output.
 * They come from [com.embabel.agent.api.common.PlatformServices.actionInterceptors], run in
 * list order, and are called for actions created from `@Action` methods.
 *
 * Failures:
 * - To stop the action, throw from [beforeAction]. The action method does not run, and no
 *   later interceptor is called.
 * - If the action method throws, [afterAction] is not called.
 * - If [afterAction] throws, the output is not bound to the blackboard.
 * - A failing interceptor ([appliesTo], [beforeAction] or [afterAction]) is never retried,
 *   so the action method never runs twice because of it. Its exception reaches the agent
 *   process as [ActionInterceptorException], with the original exception as the cause.
 * - Two kinds of exception pass through unchanged: control flow signals, such as
 *   [com.embabel.agent.core.ReplanRequestedException] to ask for a replan, and exceptions that
 *   are already not retryable, such as [com.embabel.agent.core.ActionException.Permanent].
 *
 * Retries: when the action method itself fails and the action's QoS retries it, each attempt
 * calls [beforeAction] again, and [afterAction] runs once for the attempt that succeeds.
 */
interface ActionInterceptor {

    /**
     * Whether to call this interceptor for the given action. Defaults to every action.
     */
    fun appliesTo(action: Action): Boolean = true

    /**
     * Called after the inputs are resolved, before the action method runs.
     */
    fun beforeAction(context: ActionInterceptionContext) {}

    /**
     * Called after the action method returns, before its output is bound to the blackboard.
     * @param output what the method returned; null for a null return
     */
    fun afterAction(context: ActionInterceptionContext, output: Any?) {}
}
