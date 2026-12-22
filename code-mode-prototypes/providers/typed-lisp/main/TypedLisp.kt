package com.embabel.agent.codemode.prototype.lisp

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.Execution
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxJson
import com.embabel.agent.codemode.prototype.sandbox.spi.*
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spi.DefaultServiceRuntime
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.lisp.*
import tools.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Loaded only when the application includes the interpreter and opts in to service discovery. */
class TypedLispRuntime : DefaultServiceRuntime {
    override fun sandbox() = ServiceSandbox(TypedLisp)
}

private data class Script(
    val source: String, val methods: List<ServiceFunction>, val input: String, val result: String,
)

/** The interpreter sees immutable data and synthetic receivers, never Spring beans. */
object TypedLisp : ServiceLanguage, SandboxProvider {
    override val execution = Execution.CHECKED_INTERPRETER
    override val id = "typed-lisp/1"
    override val profile = Profile("typed-lisp-jvm", setOf(Control.HOST_CALLS_ONLY, Control.CHECKED_READS), id)

    override fun validate(schema: ServiceSchema) {
        require(schema.functions.none { it.isWrite || it.service == "input" })
        shape(schema.input)
        shape(schema.result)
        schema.functions.forEach { f -> shape(f.returns); f.parameters.forEach { shape(it.type) } }
    }

    override fun callForm(function: ServiceFunction) = with(function) {
        (listOf("$service/$name", service) + parameters.map { it.name }).joinToString(" ", "(", ")")
    }

    override fun instructions(schema: ServiceSchema) = buildString {
        appendLine("Return one expression in a small typed Lisp. No imports, def, loops, interop or Markdown.")
        appendLine("The name input contains the entry record.")
        if (schema.functions.isNotEmpty()) {
            appendLine("Call ONLY these reads with the receiver first:")
            schema.functions.forEach { appendLine("${it.operation} means ${callForm(it)}") }
            appendLine("Each call returns Query T. Use (let<- [name call] expression) to bind its reply.")
            appendLine("Use sequence on a list of queries to bind their replies together.")
        }
        appendLine("Required result type: ${shape(schema.result)}")
        appendLine("A let<- expression itself returns Query. Use ordinary (let [x value y value] body) for pure calculations.")
        appendLine("Records {:key value}, required fields (:key record), homogeneous lists [a b], (fn [x] body), (if test yes no), and or not = not= < <= > >=.")
        appendLine("Use map filter mapcat reduce take drop count sum distinct concat contains? (collection first), (group-by f xs) returning entries with key and val.")
        appendLine("Use stable (sort-by f xs) or (sort-by-desc f xs) with scalar keys. Sort least significant first. No vector keys or custom comparators.")
        appendLine("first last nth return Option. Unwrap via (get-or opt default) of same type, or use (take 1 xs) for a list. No nil.")
        appendLine("Math: + - * quot mod abs min max. / mean median yield Float. Use (round n) for Int, (to-float n) for Float. Do not mix Int and Float.")
        append("Return exactly the specified result type. [] is an empty list. Use quoted strings, plain identifiers and whitespace between arguments.")
    }

    private fun script(source: String, schema: ServiceSchema) =
        Script(source, schema.functions, schema.input, schema.result)

    override fun link(source: String, schema: ServiceSchema): String =
        SandboxJson.mapper.writeValueAsString(script(source, schema))

    override fun check(source: String, schema: ServiceSchema): SourceCheck = try {
        Environment(script(source, schema)).checked
        SourceCheck.TypeChecked
    } catch (e: LispException) {
        SourceCheck.Rejected(e.reason().take(480), e.pos()?.line(), e.pos()?.column())
    } catch (e: IllegalArgumentException) {
        SourceCheck.Rejected(e.message?.take(480) ?: "Invalid Lisp expression")
    }

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        require(attempt.languageId == id)
        return object : AttemptHandle {
            private val stopped = AtomicBoolean()
            private val started = AtomicBoolean()
            override fun requestStop() { stopped.set(true) }
            override fun close() = requestStop()
            override fun await(): AttemptEnd {
                check(started.compareAndSet(false, true))
                if (stopped.get()) return AttemptEnd.Cancelled
                return try {
                    val script = SandboxJson.mapper.readValue(attempt.source, Script::class.java)
                    val env = Environment(script, data(checkNotNull(SandboxJson.parse(attempt.inputJson))))
                    val host = object : Host {
                        override fun query(statement: String, params: Map<String, Any>): List<Map<String, Any>> =
                            error("No implicit query service")
                        override fun read(type: String, method: String, self: EntityValue, args: List<Any>): Any {
                            check(!stopped.get() && type == self.type())
                            val fn = script.methods.single { it.service == type && it.name == method }
                            require(fn.parameters.size == args.size && !fn.isWrite)
                            val named = fn.parameters.map { it.name }.zip(args).toMap()
                            val reply = checkNotNull(SandboxJson.parse(port.call(fn.operation, wireJson(named, stopped))))
                            check(reply.path("kind").asString() == "ok")
                            return data(reply.required("value"))
                        }
                    }
                    val outcome = Lisp.run(env.checked, env.schema, host, 100_000, env.session)
                    require(outcome.effects().isEmpty())
                    if (stopped.get()) AttemptEnd.Cancelled
                    else AttemptEnd.Returned(wireJson(outcome.value(), stopped))
                } catch (_: Exception) {
                    if (stopped.get()) AttemptEnd.Cancelled else AttemptEnd.Failed("Interpreter refused or failed")
                }
            }
        }
    }
}

private class Environment(script: Script, input: Any = emptyMap<String, Any>()) {
    private val groups = script.methods.groupBy { it.service }
    val schema = Schema.of(groups.map { (service, functions) ->
        Schema.EntityType(service, "id", "", emptyMap(), functions.associate { fn ->
            require(!fn.isWrite)
            fn.name to Schema.Method(fn.parameters.map { Schema.Param(it.name, shape(it.type)) },
                shape(fn.returns), true, "")
        })
    }) { Schema.RowTyping.Untyped("Only listed methods are available") }

    val session = Session(groups.keys.associateWith { name ->
        Session.Defined(Type.Entity(name), EntityValue(name, mapOf("id" to name)))
    }).with("input", Session.Defined(shape(script.input), input))
    val checked: Lisp.Checked

    init {
        require(script.source.length <= 16_384) { "Lisp source exceeds 16,384 characters" }
        checked = Lisp.check(script.source, schema, Library.EMPTY, session)
        require(checked.readOnly() && checked.defines().isEmpty) { "Only read expressions are supported" }
        require(matches(shape(script.result), checked.yields())) {
            "Expected ${shape(script.result)}, got ${checked.yields()}"
        }
    }
}

private fun matches(expected: Type, actual: Type): Boolean = when {
    expected == actual -> true
    expected is Type.Row && actual is Type.Row -> expected.fields().keys == actual.fields().keys &&
        expected.fields().all { (name, field) -> matches(field, actual.fields().getValue(name)) }
    expected is Type.Con && actual is Type.Con && expected.name() == "List" && actual.name() == "List" ->
        actual.args().single() is Type.Var || matches(expected.args().single(), actual.args().single())
    else -> false
}

// Accept only the grammar emitted by WireType. Types come from the host, never the draft.
private fun shape(signature: String): Type {
    var pos = 0
    fun consume(token: String): Boolean {
        if (!signature.startsWith(token, pos)) return false
        pos += token.length
        return true
    }
    fun parse(): Type {
        var t = when {
            consume("integer") -> Type.INT
            consume("number") -> Type.FLOAT
            consume("string") -> Type.STRING
            consume("boolean") -> Type.BOOL
            consume("{") -> {
                val fields = linkedMapOf<String, Type>()
                if (!consume("}")) {
                    do {
                        val end = signature.indexOf(": ", pos)
                        require(end > pos)
                        val name = signature.substring(pos, end)
                        pos = end + 2
                        fields[name] = parse()
                    } while (consume(", "))
                    require(consume("}"))
                }
                Type.row(fields)
            }
            else -> error("Unsupported wire type")
        }
        while (consume("[]")) t = Type.list(t)
        return t
    }
    return parse().also { require(pos == signature.length) }
}

private fun data(node: JsonNode): Any = when {
    node.isObject -> node.propertyNames().associateWith { data(node.required(it)) }
    node.isArray -> node.values().map(::data)
    node.isString -> node.stringValue()
    node.isBoolean -> node.booleanValue()
    node.isIntegralNumber && node.canConvertToInt() -> node.longValue()
    node.isFloatingPointNumber && node.doubleValue().isFinite() -> node.doubleValue()
    else -> error("Invalid projected value")
}

// Do not materialize another copy of an arbitrarily large or shared graph before checking its size.
// The host separately enforces its (possibly smaller) per-attempt policy.
private const val MAX_WIRE_BYTES = 256 * 1024

internal fun wireJson(value: Any, stopped: AtomicBoolean): String {
    val sink = object : ByteArrayOutputStream() {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            require(length <= MAX_WIRE_BYTES - size())
            super.write(bytes, offset, length)
        }

        override fun write(byte: Int) {
            require(size() < MAX_WIRE_BYTES)
            super.write(byte)
        }
    }
    SandboxJson.mapper.createGenerator(sink).use { generator ->
        fun emit(item: Any?, depth: Int) {
            check(!stopped.get() && !Thread.currentThread().isInterrupted)
            require(depth <= 64)
            when (item) {
                is String -> {
                    require(item.length <= MAX_WIRE_BYTES)
                    generator.writeString(item)
                }
                is Boolean -> generator.writeBoolean(item)
                is Long -> generator.writeNumber(item)
                is Double -> {
                    require(item.isFinite())
                    generator.writeNumber(item)
                }
                is List<*> -> {
                    generator.writeStartArray()
                    item.forEach { emit(it, depth + 1) }
                    generator.writeEndArray()
                }
                is Map<*, *> -> {
                    generator.writeStartObject()
                    item.forEach { (key, field) ->
                        require(key is String && key.length <= MAX_WIRE_BYTES)
                        generator.writeName(key)
                        emit(field, depth + 1)
                    }
                    generator.writeEndObject()
                }
                else -> error("Value cannot cross the service boundary")
            }
        }
        emit(value, 0)
    }
    return sink.toString(Charsets.UTF_8)
}
