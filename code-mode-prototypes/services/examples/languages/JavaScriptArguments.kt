package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.services.api.ServiceFunction
import com.embabel.agent.codemode.prototype.services.api.ServiceSchema
import com.embabel.agent.codemode.prototype.services.api.SourceCheck
import org.mozilla.javascript.Token
import org.mozilla.javascript.ast.*

/** Check direct service.method(...) calls only. Computed values still need the host's wire checks. */
internal fun checkArguments(root: AstRoot, schema: ServiceSchema, source: String): SourceCheck.Rejected? {
    val services = schema.functions.groupBy { it.service }
    var rejection: SourceCheck.Rejected? = null
    root.visit { node ->
        if (rejection == null && node is FunctionCall && node !is NewExpression) {
            rejection = node.checkCall(services, source)
        }
        rejection == null
    }
    return rejection
}

private fun FunctionCall.checkCall(
    services: Map<String, List<ServiceFunction>>, source: String,
): SourceCheck.Rejected? {
    val access = target as? PropertyGet ?: return null
    val receiver = access.target as? Name ?: return null
    val methods = services[receiver.identifier] ?: return null
    if (receiver.shadowed()) return null

    fun reject(node: AstNode, message: String): SourceCheck.Rejected {
        val offset = node.absolutePosition
        val start = source.lastIndexOfAny(charArrayOf('\r', '\n', '\u2028', '\u2029'), offset - 1)
        return SourceCheck.Rejected(message, node.lineno, offset - start)
    }

    val name = access.property.identifier
    val method = methods.firstOrNull { it.name == name }
        ?: return reject(access.property, "${receiver.identifier}.$name is not an available service method")
    if (arguments.size != method.parameters.size) {
        return reject(access.property, "${method.operation} expects ${method.parameters.size} arguments, got ${arguments.size}")
    }
    for ((index, argument) in arguments.withIndex()) {
        val kind = argument.literalKind() ?: continue
        val param = method.parameters[index]
        if (param.type == kind || param.type == "number" && kind == "integer" ||
            param.type.endsWith("[]") && kind == "array" || param.type.endsWith("}") && kind == "object") continue
        return reject(argument, "${method.operation}: argument ${index + 1} (${param.name}) expects ${param.type}, got $kind")
    }
    return null
}

// Rhino's parser does not link every nested function scope to its enclosing function.
private fun Name.shadowed() = generateSequence(parent) { it.parent }.any {
    when (it) {
        is WithStatement -> true
        is CatchClause -> it.varName.identifier == identifier
        is FunctionNode -> it.name == identifier || it.getSymbol(identifier) != null
        is Scope -> it.getSymbol(identifier) != null
        else -> false
    }
}

private fun AstNode.literalKind(): String? = when (this) {
    is ParenthesizedExpression -> expression.literalKind()
    is StringLiteral -> "string"
    is KeywordLiteral -> when (type) {
        Token.TRUE, Token.FALSE -> "boolean"
        Token.NULL -> "null"
        else -> null
    }
    is ArrayLiteral -> "array"
    is ObjectLiteral -> "object"
    is NumberLiteral -> number.kind()
    is UnaryExpression -> when (operator) {
        Token.NEG -> (operand as? NumberLiteral)?.number?.let { (-it).kind() }
        Token.POS -> (operand as? NumberLiteral)?.number?.kind()
        else -> null
    }
    else -> null
}

private fun Double.kind() = when {
    !isFinite() -> "non-finite number"
    this == toInt().toDouble() -> "integer"
    else -> "number"
}
