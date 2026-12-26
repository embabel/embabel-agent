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
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.Blackboard
import com.embabel.agent.core.ProcessContext

/**
 * What an [ActionInterceptor] sees about the action being run.
 * @param action the action
 * @param inputs the action's domain inputs, read from the blackboard by binding name, in the
 * order of [Action.inputs]. They are the same objects as on the blackboard, not copies.
 * Framework parameters of the `@Action` method, such as `OperationContext` or `Ai`, are not
 * included.
 * @param processContext the process the action runs in
 */
class ActionInterceptionContext(
    val action: Action,
    val inputs: List<Any>,
    val processContext: ProcessContext,
) {

    val blackboard: Blackboard
        get() = processContext.blackboard

    val agentProcess: AgentProcess
        get() = processContext.agentProcess
}
