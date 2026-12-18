package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.codemode.prototype.g.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.g.spi.JavaScript
import com.embabel.agent.api.common.OperationContext
import java.util.function.Function

/**
 * The application registers a factory once. Every codeMode() call resolves a fresh view for
 * this Action and process. Only the resulting annotated signatures reach the author.
 */
class ProgrammingEnvironment @JvmOverloads constructor(
    override val sandbox: ServiceSandbox,
    private val language: ServiceLanguage = JavaScript,
    private val bindings: Function<OperationContext, ServiceCatalog>,
) : CodeModeSupport {
    override fun OperationContext.codeMode(): CodeModeInvocation {
        val catalog = bindings.apply(this)
        return CodeModeInvocation(CodeMode(this), sandbox, catalog, selections = emptyMap(), language = language)
    }
}
