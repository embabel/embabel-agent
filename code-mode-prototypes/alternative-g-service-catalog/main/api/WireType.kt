package com.embabel.agent.codemode.prototype.g.api

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaConstructor
import kotlin.reflect.jvm.javaType

/** One declared shape drives the program signature and both directions of the JSON boundary. */
internal class WireType private constructor(
    val signature: String,
    private val hostType: Class<*>,
    private val check: (JsonNode) -> Boolean,
    private val read: (JsonNode) -> Any,
    private val write: (Any) -> JsonNode,
) {
    fun accepts(node: JsonNode): Boolean = check(node)

    fun decode(node: JsonNode): Any {
        require(accepts(node)) { "Expected $signature" }
        return read(node)
    }

    fun encode(value: Any): JsonNode {
        require(hostType.isInstance(value)) { "Expected $signature" }
        return write(value).also { require(accepts(it)) { "Invalid $signature result" } }
    }

    companion object {
        private val json = JsonNodeFactory.instance

        /** An invocation without an application input passes exactly {} to main. */
        fun emptyInput() = WireType("{}", Unit::class.java, { it.isObject && it.size() == 0 },
            { Unit }, { json.objectNode() })

        fun of(type: Type): WireType = resolve(type, emptySet())

        private fun resolve(type: Type, enclosing: Set<Class<*>>): WireType = when (type) {
            String::class.java -> WireType(
                "string", String::class.java, { it.isString }, { it.stringValue() }, { json.stringNode(it as String) }
            )
            Boolean::class.java, Boolean::class.javaObjectType -> WireType(
                "boolean", Boolean::class.javaObjectType, { it.isBoolean }, { it.booleanValue() }, { json.booleanNode(it as Boolean) }
            )
            Int::class.java, Int::class.javaObjectType -> WireType(
                "integer", Int::class.javaObjectType, { it.isIntegralNumber && it.canConvertToInt() },
                { it.intValue() }, { json.numberNode(it as Int) }
            )
            Double::class.java, Double::class.javaObjectType -> WireType(
                "number", Double::class.javaObjectType, { it.isNumber && it.doubleValue().isFinite() },
                { it.doubleValue() }, { json.numberNode(it as Double) }
            )
            is ParameterizedType -> {
                require(type.rawType == List::class.java) { "Unsupported wire type $type" }
                val element = resolve(type.actualTypeArguments.single(), enclosing)
                WireType(
                    "${element.signature}[]", List::class.java,
                    { it.isArray && it.all(element::accepts) },
                    { node -> node.asIterable().map(element.read) },
                    { list -> json.arrayNode().apply { (list as List<*>).forEach { add(element.encode(requireNotNull(it))) } } }
                )
            }
            is Class<*> -> dto(type, enclosing)
            else -> throw IllegalArgumentException("Unresolved wire type $type")
        }

        private fun nonNull(type: KType): Boolean =
            !type.isMarkedNullable && type.arguments.all { it.type?.let(::nonNull) == true }

        private data class Member(val name: String, val wire: WireType, val get: (Any) -> Any?)

        private fun dto(type: Class<*>, enclosing: Set<Class<*>>): WireType {
            require(type !in enclosing) { "Recursive wire type $type" }
            require(Modifier.isFinal(type.modifiers) && type.typeParameters.isEmpty() &&
                (type.isRecord || type.kotlin.isData)) { "Expected a record or data class, got $type" }

            // Only public constructor components cross the boundary. Extra getters stay on the host.
            val primary = if (type.kotlin.isData) type.kotlin.primaryConstructor else null
            val properties = primary?.let {
                val declared = type.kotlin.declaredMemberProperties.associateBy { it.name }
                it.parameters.map { parameter ->
                    require(nonNull(parameter.type)) { "Nullable field in $type" }
                    declared.getValue(requireNotNull(parameter.name)).also { property ->
                        require(property.visibility == KVisibility.PUBLIC) { "Non-public field in $type" }
                    }
                }
            }
            val members = if (type.isRecord) {
                type.recordComponents.map { component ->
                    val accessor = component.accessor
                    require(Modifier.isPublic(accessor.modifiers) && accessor.trySetAccessible())
                    Member(component.name, resolve(component.genericType, enclosing + type)) { accessor.invoke(it) }
                }
            } else {
                requireNotNull(properties).map { property ->
                    property.isAccessible = true
                    Member(property.name, resolve(property.returnType.javaType, enclosing + type)) { property.call(it) }
                }
            }
            require(members.all { it.name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) &&
                it.name !in setOf("__proto__", "prototype", "constructor") }) { "Invalid field name in $type" }
            val constructor = if (type.isRecord) {
                type.getDeclaredConstructor(*type.recordComponents.map { it.type }.toTypedArray())
            } else requireNotNull(primary?.javaConstructor)
            require(constructor.trySetAccessible())
            return WireType(
                members.joinToString(", ", "{", "}") { "${it.name}: ${it.wire.signature}" },
                type,
                { node -> node.isObject && node.size() == members.size &&
                    members.all { it.wire.accepts(node.path(it.name)) } },
                { node -> constructor.newInstance(*members.map { it.wire.read(node.required(it.name)) }.toTypedArray()) },
                { value -> json.objectNode().apply {
                    members.forEach { set(it.name, it.wire.encode(requireNotNull(it.get(value)))) }
                } }
            )
        }
    }
}
