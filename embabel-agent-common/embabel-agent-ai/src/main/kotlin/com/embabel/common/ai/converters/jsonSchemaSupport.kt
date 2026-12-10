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
package com.embabel.common.ai.converters

import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import jakarta.validation.constraints.NotNull
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.Metadata
import kotlin.reflect.KProperty1
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

private val logger = LoggerFactory.getLogger("com.embabel.common.ai.converters.jsonSchemaSupport")

private val jsonSchemaObjectMapper = JsonMapper.builder().build()

private val unsupportedJsonSchemaKeywords = setOf(
    "\$ref",
    "oneOf",
    "anyOf",
    "allOf",
    "not",
    "if",
    "then",
    "else",
    "dependentSchemas",
    "patternProperties",
    "unevaluatedProperties",
    "prefixItems",
    "contains",
)

private val schemaPropertyMetadataCache = ConcurrentHashMap<Class<*>, Map<String, SchemaPropertyMetadata>>()

private val kotlinNullableWithoutDefaultCache = ConcurrentHashMap<Class<*>, Set<String>>()

/**
 * Parse JSON Schema text into a [JsonNode].
 *
 * Returns `null` when the input is not valid JSON.
 */
fun parseJsonSchema(schema: String): JsonNode? =
    runCatching { jsonSchemaObjectMapper.readTree(schema) }.getOrNull()

/**
 * Return the schema `type` value if present.
 */
fun JsonNode.schemaType(): String? = get("type")?.let { if (it.isArray) null else it.asString() }

/**
 * Return the `properties` node if present.
 *
 * This is a raw JSON Schema access helper. It does not interpret provider rules.
 */
fun JsonNode.propertiesNode(): JsonNode? = get("properties")

/**
 * Return the `required` property names declared by the schema.
 *
 * Non-text entries are ignored.
 */
fun JsonNode.requiredFieldNames(): Set<String> =
    get("required")
        ?.takeIf { it.isArray }
        ?.mapNotNull { if (it.isString) it.asString() else null }
        ?.toSet()
        .orEmpty()

/**
 * Return the `additionalProperties` node if present.
 */
fun JsonNode.additionalPropertiesNode(): JsonNode? = get("additionalProperties")

/**
 * Return the `items` node if present.
 */
fun JsonNode.itemsNode(): JsonNode? = get("items")

/**
 * Normalize the schema's `required` arrays from trusted type metadata.
 *
 * This is deliberately conservative. It uses only signals Embabel already trusts:
 * Kotlin nullability, explicit `@JsonProperty(required = true)`, bean validation
 * `@NotNull`, and Java primitives.
 *
 * A Kotlin `T?` primary-constructor property without a default is required too when its schema admits
 * `null`, as the schema generator renders it for a [JacksonOutputConverter]: native structured
 * output needs every property required, and the model then answers `null` instead of omitting
 * the property. A `T?` with a default, or declared in the class body, stays optional unless
 * annotated, so the default applies.
 */
fun JsonNode.normalizeRequiredFields(type: java.lang.reflect.Type, objectMapper: ObjectMapper): JsonNode =
    apply {
        val javaType = objectMapper.typeFactory.constructType(type)
        normalizeRequiredFields(this, javaType, objectMapper, this, Collections.newSetFromMap(IdentityHashMap()))
        logger.debug("Normalized schema for {}: {}", type.typeName, this)
    }

/**
 * Walk the generated schema tree and normalize object `required` arrays from trusted type metadata.
 *
 * Traversal is conservative and order-aware:
 * - local `$ref` targets are resolved first, so referenced object definitions are normalized in place
 * - an `anyOf` with one non-null branch is walked through, as a nullable `$ref` or enum is wrapped in one;
 *   one with several non-null branches holds polymorphic subtypes and is left as generated
 * - each node is normalized once, so a type that refers to itself through `$ref` cannot loop
 * - object nodes are then matched against the runtime type's property metadata
 * - array `items` and object `additionalProperties` are traversed recursively when they contain object schemas
 *
 * This keeps the schema-compatible subset small and predictable while avoiding repeated reflection work.
 */
private fun normalizeRequiredFields(
    schemaNode: JsonNode,
    javaType: JavaType,
    objectMapper: ObjectMapper,
    rootSchemaNode: JsonNode,
    visitedNodes: MutableSet<ObjectNode>,
) {
    val objectNode = schemaNode as? ObjectNode ?: return
    if (!visitedNodes.add(objectNode)) {
        return
    }

    resolveLocalSchemaRef(rootSchemaNode, objectNode)?.let { resolvedNode ->
        normalizeRequiredFields(resolvedNode, javaType, objectMapper, rootSchemaNode, visitedNodes)
        return
    }

    objectNode.get("anyOf")?.takeIf { it.isArray }?.let { branches ->
        // Only a nullable wrapper's single branch has javaType's properties. Several non-null
        // branches are polymorphic subtypes; walking them with the base type would drop
        // subtype-only required fields, so they keep the generator's own required lists.
        branches.singleOrNull { it.schemaType() != "null" }?.let { branch ->
            normalizeRequiredFields(branch, javaType, objectMapper, rootSchemaNode, visitedNodes)
        }
        return
    }

    when {
        objectNode.schemaType() == "array" || objectNode.itemsNode() != null -> {
            normalizeArraySchema(objectNode, javaType, objectMapper, rootSchemaNode, visitedNodes)
        }

        objectNode.schemaType() == "object" ||
            objectNode.propertiesNode() != null ||
            objectNode.additionalPropertiesNode() != null -> {
            normalizeObjectSchema(objectNode, javaType, objectMapper, rootSchemaNode, visitedNodes)
        }
    }
}

private fun normalizeObjectSchema(
    objectNode: ObjectNode,
    javaType: JavaType,
    objectMapper: ObjectMapper,
    rootSchemaNode: JsonNode,
    visitedNodes: MutableSet<ObjectNode>,
) {
    val required = linkedSetOf<String>()
    val propertiesByName = resolveSchemaPropertyMetadata(javaType, objectMapper)
    val propertiesNode = objectNode.propertiesNode() as? ObjectNode

    propertiesNode?.propertyNames()?.forEach { propertyName ->
        val propertySchema = propertiesNode.get(propertyName) as? ObjectNode ?: return@forEach
        val property = propertiesByName[propertyName] ?: return@forEach

        // Kotlin puts nullability in the type: a non-null `T` is already in property.required. A `T?`
        // primary-constructor parameter without a default is required too, since native output needs
        // every property and the model can answer null for it. admitsNull first checks the generator really rendered it nullable,
        // so the model is never made to send a value it has no way to leave empty.
        if (property.required || (property.kotlinNullableWithoutDefault && propertySchema.admitsNull(rootSchemaNode))) {
            required.add(propertyName)
        }

        property.childType?.let { childType ->
            normalizeRequiredFields(propertySchema, childType, objectMapper, rootSchemaNode, visitedNodes)
        }
    }

    if (required.isEmpty()) {
        objectNode.remove("required")
    } else {
        objectNode.set("required", objectMapper.valueToTree<JsonNode>(required))
    }

    objectNode.additionalPropertiesNode()?.let { additionalProperties ->
        if (additionalProperties is ObjectNode) {
            javaType.contentType?.let { contentType ->
                normalizeRequiredFields(additionalProperties, contentType, objectMapper, rootSchemaNode, visitedNodes)
            }
        }
    }
}

private fun normalizeArraySchema(
    objectNode: ObjectNode,
    javaType: JavaType,
    objectMapper: ObjectMapper,
    rootSchemaNode: JsonNode,
    visitedNodes: MutableSet<ObjectNode>,
) {
    val itemsNode = objectNode.itemsNode()
    if (itemsNode is ObjectNode) {
        javaType.contentType?.let { contentType ->
            normalizeRequiredFields(itemsNode, contentType, objectMapper, rootSchemaNode, visitedNodes)
        }
    }
}

private fun resolveLocalSchemaRef(rootSchemaNode: JsonNode, schemaNode: ObjectNode): ObjectNode? {
    val ref = schemaNode.get("\$ref")?.takeIf { it.isString }?.asString() ?: return null
    if (!ref.startsWith("#/")) {
        return null
    }

    val target = ref
        .removePrefix("#/")
        .split('/')
        .fold(rootSchemaNode) { current, token ->
            current.get(token) ?: return null
        }

    return target as? ObjectNode
}

private fun resolveSchemaPropertyMetadata(
    javaType: JavaType,
    objectMapper: ObjectMapper,
): Map<String, SchemaPropertyMetadata> {
    return schemaPropertyMetadataCache.computeIfAbsent(javaType.rawClass) { rawType ->
        if (rawType.isAnnotationPresent(Metadata::class.java)) {
            resolveKotlinSchemaPropertyMetadata(javaType, objectMapper)
        } else {
            resolveJavaSchemaPropertyMetadata(rawType, objectMapper)
        }
    }
}

private fun resolveKotlinSchemaPropertyMetadata(
    javaType: JavaType,
    objectMapper: ObjectMapper,
): Map<String, SchemaPropertyMetadata> {
    val rawType = javaType.rawClass
    // Jackson 3 replaced SerializationConfig.introspect(JavaType) with a ClassIntrospector chain.
    // classIntrospectorInstance() is already operation-scoped (it calls forOperation internally).
    val config = objectMapper.serializationConfig()
    val introspector = config.classIntrospectorInstance()
    val annotatedClass = introspector.introspectClassAnnotations(javaType)
    val beanDescription = introspector.introspectForSerialization(javaType, annotatedClass)
    return beanDescription.findProperties().associate { property ->
        property.name to property.toSchemaPropertyMetadata(rawType)
    }
}

private fun resolveJavaSchemaPropertyMetadata(
    rawType: Class<*>,
    objectMapper: ObjectMapper,
): Map<String, SchemaPropertyMetadata> {
    return rawType.declaredFields
        .asSequence()
        .filterNot { Modifier.isStatic(it.modifiers) }
        .associate { field ->
            field.name to field.toSchemaPropertyMetadata(objectMapper)
        }
}

private fun BeanPropertyDefinition.toSchemaPropertyMetadata(
    ownerType: Class<*>,
): SchemaPropertyMetadata {
    // internalName is the Kotlin property name even when @JsonProperty or a naming strategy renames it.
    val kotlinProperty = findKotlinProperty(ownerType, internalName)
        ?: if (name != internalName) findKotlinProperty(ownerType, name) else null
    val required = isRequired ||
        hasTrustedRequiredAnnotation(primaryMember) ||
        hasTrustedRequiredAnnotation(field) ||
        hasTrustedRequiredAnnotation(getter) ||
        kotlinProperty?.returnType?.isMarkedNullable == false

    return SchemaPropertyMetadata(
        required = required,
        childType = primaryMember?.type?.let { type ->
            if (type.isReferenceType) type.referencedType ?: type.containedType(0) else type
        },
        kotlinNullableWithoutDefault = kotlinProperty?.let { isKotlinNullableWithoutDefault(ownerType, it.name) } == true,
    )
}

private fun Field.toSchemaPropertyMetadata(objectMapper: ObjectMapper): SchemaPropertyMetadata {
    val required = type.isPrimitive ||
        getAnnotation(JsonProperty::class.java)?.required == true ||
        isAnnotationPresent(NotNull::class.java)

    val javaType = objectMapper.typeFactory.constructType(genericType)
    return SchemaPropertyMetadata(
        required = required,
        childType = if (javaType.isReferenceType) javaType.referencedType ?: javaType.containedType(0) else javaType,
    )
}

private fun hasTrustedRequiredAnnotation(member: tools.jackson.databind.introspect.AnnotatedMember?): Boolean {
    return member != null && (
        member.getAnnotation(JsonProperty::class.java)?.required == true ||
            member.hasAnnotation(NotNull::class.java)
        )
}

/**
 * True when [propertyName] is a Kotlin `T?` primary-constructor parameter of [ownerType] without
 * a default value. Such a property is rendered required and nullable.
 * False for Java classes and for names that are not Kotlin properties.
 *
 * A `T?` with a default, such as `val retries: Int? = 3`, keeps the plain optional schema:
 * a required property would make a native model answer `null`, and Jackson's Kotlin module
 * binds that `null` over the default, which it applies only to a missing property.
 * Any other `T?`, such as one declared in the class body (`var retries: Int? = 3`), is not known
 * to lack a default, so it keeps the plain optional schema too. An inherited property is judged
 * by the primary constructor of the class declaring it, unless [ownerType]'s own primary
 * constructor gives a parameter of that name a default.
 */
internal fun isKotlinNullableWithoutDefault(ownerType: Class<*>, propertyName: String): Boolean =
    propertyName in kotlinNullableWithoutDefaultNames(ownerType)

// Cached per class: the schema generator asks once per field each time it builds a schema,
// and a converter, so a schema, is built for every LLM call.
private fun kotlinNullableWithoutDefaultNames(ownerType: Class<*>): Set<String> =
    kotlinNullableWithoutDefaultCache.computeIfAbsent(ownerType, ::computeKotlinNullableWithoutDefaultNames)

// Not cached itself: ConcurrentHashMap.computeIfAbsent must not update the map from its own mapping function.
private fun computeKotlinNullableWithoutDefaultNames(type: Class<*>): Set<String> {
    if (!type.isAnnotationPresent(Metadata::class.java)) {
        return emptySet()
    }
    val parameters = type.kotlin.primaryConstructor?.parameters.orEmpty()
    val parametersWithDefault = parameters.filter { it.isOptional }.mapNotNullTo(HashSet()) { it.name }
    val parametersWithoutDefault = parameters.filterNot { it.isOptional }.mapNotNullTo(HashSet()) { it.name }
    val declaredNames = type.kotlin.declaredMemberProperties.mapTo(HashSet()) { it.name }
    val inheritedWithoutDefault = type.superclass?.let(::computeKotlinNullableWithoutDefaultNames).orEmpty()
    return type.kotlin.memberProperties
        .filter { property ->
            property.returnType.isMarkedNullable &&
                property.name !in parametersWithDefault &&
                if (property.name in declaredNames) {
                    property.name in parametersWithoutDefault
                } else {
                    property.name in inheritedWithoutDefault
                }
        }
        .mapTo(HashSet()) { it.name }
}

private fun findKotlinProperty(ownerType: Class<*>, propertyName: String): KProperty1<*, *>? {
    if (!ownerType.isAnnotationPresent(Metadata::class.java)) {
        return null
    }
    return ownerType.kotlin.memberProperties.firstOrNull { it.name == propertyName }
}

/**
 * True when the schema accepts JSON `null`: a `["T", "null"]` type union, or an `anyOf`
 * with a `{"type": "null"}` branch, which the schema generator uses for nullable enums and for
 * a `$ref` to a type also referenced as non-null. A type referenced only as nullable gets a
 * nullable definition of its own, reached by a plain local `$ref`, which is followed here.
 */
private fun JsonNode.admitsNull(rootSchemaNode: JsonNode): Boolean {
    val resolved = (this as? ObjectNode)?.let { resolveLocalSchemaRef(rootSchemaNode, it) } ?: this
    val type = resolved.get("type")
    if (type != null && type.isArray && type.any { it.isString && it.asString() == "null" }) {
        return true
    }
    return resolved.get("anyOf")?.takeIf { it.isArray }?.any { it.schemaType() == "null" } == true
}

private data class SchemaPropertyMetadata(
    val required: Boolean,
    val childType: JavaType?,
    val kotlinNullableWithoutDefault: Boolean = false,
)

/**
 * True when the schema node contains keywords that are not part of the conservative
 * native-structured-output subset currently supported by Embabel.
 *
 * This is a recursive walk over the schema tree. It is intentionally stricter than
 * generic JSON Schema validity because the goal is to answer a narrower question:
 * "is this safe to try as provider-native structured output?"
 */
fun JsonNode.hasUnsupportedJsonSchemaKeywords(): Boolean {
    if (unsupportedJsonSchemaKeywords.any(::has)) {
        return true
    }

    return when {
        isObject -> propertyNames().asSequence().any { fieldName ->
            get(fieldName)?.hasUnsupportedJsonSchemaKeywords() == true
        }
        isArray -> values().asSequence().any { it.hasUnsupportedJsonSchemaKeywords() }
        else -> false
    }
}
