package com.embabel.agent.codemode.prototype.services.spi

import com.embabel.agent.codemode.prototype.sandbox.api.Execution
import com.embabel.agent.codemode.prototype.sandbox.api.JAVASCRIPT_ABI
import com.embabel.agent.codemode.prototype.services.api.ServiceFunction
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.api.ServiceSchema
import com.embabel.agent.codemode.prototype.services.api.SourceCheck

/** Describe and link one calling convention. Never pass a managed receiver or a grant to a worker. */
interface ServiceLanguage {
    val id: String
    val execution: Execution get() = Execution.WORKER
    fun validate(schema: ServiceSchema) {}
    fun instructions(schema: ServiceSchema): String
    fun callForm(function: ServiceFunction): String

    /** Inspect a draft without evaluating it. Runtime admission and linking are separate. */
    fun check(source: String, schema: ServiceSchema): SourceCheck = SourceCheck.Unavailable
    fun link(source: String, schema: ServiceSchema): String
}

/** An optional installed default. Explicit application configuration always takes precedence. */
fun interface DefaultServiceRuntime {
    fun sandbox(): ServiceSandbox
}

object JavaScript : ServiceLanguage {
    override val id = JAVASCRIPT_ABI
    override fun callForm(function: ServiceFunction) =
        function.operation + function.parameters.joinToString(", ", "(", ")") { it.name }

    override fun instructions(schema: ServiceSchema) =
        buildString {
            appendLine("Write only the source of one synchronous JavaScript function main(input).")
            appendLine("Use ES5 syntax with var, arrays and plain objects. No imports, async, Markdown or type annotations.")
            appendLine("Call the listed functions directly using positional arguments. They return values or throw.")
            appendLine("The signatures use integer for a signed 32-bit number and T[] for an array of T.")
            // A hoisted var can hide a host service even on the right side of its own initializer.
            val services = schema.functions.map { it.service }.distinct()
            if (services.isNotEmpty()) {
                appendLine("Do not declare local variables named ${services.joinToString(", ")}. " +
                    "Use different names for the replies.")
            }
        }.trimEnd()

    // All interpolated names are validated identifiers. Descriptions and application data stay out of source.
    // The host checks every operation independently of the convenience functions in the guest.
    override fun link(source: String, schema: ServiceSchema): String {
        val services = schema.functions.groupBy { it.service }
        val parameters = (listOf("input") + services.keys).joinToString(", ")
        val bindings = services.values.map { methods ->
            methods.joinToString(", ", "{", "}") { method ->
                val names = method.parameters.joinToString(", ") { "'${it.name}'" }
                "${method.name}: bind('${method.operation}', [$names])"
            }
        }
        val arguments = (listOf("input") + bindings).joinToString(", ")
        return """
            var main = (function (run) {
              return function (input, host) {
                function bind(operation, names) {
                  return function () {
                    if (arguments.length !== names.length) throw new TypeError('Wrong number of arguments');
                    var args = {};
                    for (var i = 0; i < names.length; i++) args[names[i]] = arguments[i];
                    var reply = host.call(operation, args);
                    if (reply.kind !== 'ok') throw new Error(reply.kind);
                    return reply.value;
                  };
                }
                return run($arguments);
              };
            })(function ($parameters) {
              'use strict';
        """.trimIndent() + "\n" + source + "\nreturn main(input);\n});"
    }
}
