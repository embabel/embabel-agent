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
package com.embabel.agent.spi.action

import com.embabel.agent.core.Action

/**
 * Called before and after an action runs.
 *
 * Interceptors only observe in this version: they can't change the inputs or the output.
 * To stop the action, throw. The exception is handled like any other the action
 * throws, so ReplanRequestedException asks for a replan and any other exception
 * fails the action.
 *
 * Interceptors come from [com.embabel.agent.api.common.PlatformServices.actionInterceptors]
 * and run in list order.
 * Called for actions created from `@Action` methods.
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
