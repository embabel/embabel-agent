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

import com.embabel.agent.api.tool.codemode.CodeModeContext
import com.embabel.agent.api.tool.codemode.CodeModeTool
import org.jetbrains.annotations.ApiStatus

/**
 * Create a read-only Tool bound to the application's request policy. An empty [CodeModeContext]
 * permits computation without host operations. Never fall back to ambient registrations.
 * Use trusted host policy to establish read-only behavior before advertising each operation.
 * Recheck current permissions at dispatch and release. A retry may reuse a prior text result
 * without invoking the Tool. If access can change, require a check outside that cache or
 * decline to offer the operation.
 */
@ApiStatus.Experimental
fun interface CodeModeToolFactory {
    fun create(context: CodeModeContext): CodeModeTool

    /** Start with no host operations. */
    fun create(): CodeModeTool = create(CodeModeContext())
}
