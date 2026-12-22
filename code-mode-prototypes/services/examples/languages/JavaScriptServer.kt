package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.services.api.ServiceSchema
import com.embabel.agent.codemode.prototype.services.api.SourceCheck
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.NativeLanguageServer
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.Parser
import org.mozilla.javascript.ast.FunctionNode

/** Rhino parses the ES5 authoring convention. GraalVM remains responsible for execution. */
internal object ParsedJavaScript : ServiceLanguage by JavaScript {
    override fun check(source: String, schema: ServiceSchema): SourceCheck = try {
        val root = Parser().parse(source, "draft", 1)
        val main = root.firstChild as? FunctionNode
        if (main == null || main.next != null || main.name != "main" ||
            main.params.singleOrNull()?.toSource() != "input") {
            SourceCheck.Rejected("Expected one function main(input) declaration")
        } else SourceCheck.SyntaxChecked
    } catch (e: EvaluatorException) {
        SourceCheck.Rejected(e.details().take(480), e.lineNumber().takeIf { it > 0 }, e.columnNumber().takeIf { it > 0 })
    }
}

internal val javaScriptServer = NativeLanguageServer(ParsedJavaScript)
