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
package com.embabel.agent.spi.codemode

import com.embabel.agent.api.codemode.CodeMode
import com.embabel.agent.api.codemode.CodeModeSelection
import com.embabel.agent.api.common.OperationContext
import org.jetbrains.annotations.ApiStatus

/**
 * Platform-local binding for code mode. Resolve fresh authority for this caller on each
 * invocation and enforce [scope] in the host, the worker bindings and the author prompt.
 * A null scope requires explicit selection. Never infer a write grant from a declaration.
 */
@ApiStatus.Experimental
fun interface CodeModeProvider {
    fun invocation(context: OperationContext, scope: CodeModeSelection?): CodeMode
}
