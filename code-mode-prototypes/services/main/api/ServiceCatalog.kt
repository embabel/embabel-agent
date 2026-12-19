package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.annotation.CodeModeParam
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.services.spring.SpringAuthorization
import org.springframework.aop.support.AopUtils
import org.springframework.context.ApplicationContext
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.util.ClassUtils
import tools.jackson.databind.JsonNode
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.function.Predicate
import kotlin.reflect.KFunction
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.extensionReceiverParameter
import kotlin.reflect.full.instanceParameter
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.javaMethod
import kotlin.reflect.jvm.kotlinFunction

data class ServiceParameter(val name: String, val type: String, val description: String)

data class ServiceFunction(
    val service: String,
    val serviceDescription: String,
    val name: String,
    val description: String,
    val parameters: List<ServiceParameter>,
    val returns: String,
    val maxCalls: Int,
    val isWrite: Boolean = false,
    val resultDescription: String = "",
) {
    val operation: String get() = "$service.$name"
}

/** Only the descriptions leave the host. Each binding retains the original managed receiver. */
class ServiceCatalog private constructor(
    private val views: List<Pair<Class<*>, Any>>,
    private val writes: Map<Method, Predicate<JsonNode>> = emptyMap(),
    selected: List<Binding>? = null,
) {
    private val bindings: Map<String, Binding>
    val functions: List<ServiceFunction>

    init {
        val entries = (selected ?: register()).sortedBy { it.function.operation }
        bindings = entries.associateBy { it.function.operation }
        require(bindings.size == entries.size) { "Duplicate operation in programming environment" }
        functions = java.util.List.copyOf(entries.map { it.function })
    }

    private fun register(): List<Binding> {
        val names = mutableSetOf<String>()
        val grants = IdentityHashMap<Any, MutableSet<Method>>()
        val entries = views.flatMap { (view, bean) ->
            val named = view.getDeclaredAnnotation(CodeModeService::class.java)
            val targetClass = ClassUtils.getUserClass(AopUtils.getTargetClass(bean))
            val service = CodeModeService(
                description = named?.description.orEmpty()
                    .ifBlank { targetClass.getDeclaredAnnotation(CodeModeService::class.java)?.description.orEmpty() }
                    .ifBlank { view.simpleName },
                name = named?.name.orEmpty().ifEmpty { view.simpleName.replaceFirstChar(Char::lowercase) },
            )
            require(Modifier.isPublic(view.modifiers)) { "Inaccessible view ${view.name}" }
            require(names.add(identifier(service.name))) { "Duplicate script service ${service.name}" }
            require(service.description.isNotBlank()) { "Missing description for ${service.name}" }
            val methods = view.declaredMethods.filterNot { it.isBridge || it.isSynthetic }
            val reads = methods.filter { it.isAnnotationPresent(CodeModeRead::class.java) }
            val eligible = eligibleWrites(view)
            require(reads.isNotEmpty() || eligible.isNotEmpty()) { "No code mode operations on ${view.name}" }
            val enabledWrites = eligible.filter { it in writes }
            (reads + enabledWrites).map { method ->
                require(methods.count { it.name == method.name } == 1) { "Overloaded script method $method" }
                // An interface and its implementation must not issue independent budgets for the same call.
                val target = AopUtils.getMostSpecificMethod(method, targetClass)
                require(grants.getOrPut(bean) { mutableSetOf() }.add(target)) { "Duplicate grant for $target" }
                Binding(service, bean, method, target, writes[method])
            }
        }
        require(entries.filter { it.function.isWrite }.map { it.method }.toSet() == writes.keys) {
            "Only a selected @CodeModeWrite method can receive a write grant"
        }
        return entries
    }

    /** Check live host authority before the effect and again before releasing its result. */
    fun allowWrite(operation: KFunction<*>, authorize: Predicate<JsonNode>): ServiceCatalog =
        allowWrite(declaredMethod(operation), authorize)

    /** The exact registered view must declare one eligible write, whether or not it is already granted. */
    fun allowWrite(view: Class<*>, authorize: Predicate<JsonNode>): ServiceCatalog {
        require(views.isNotEmpty()) { "Grant writes on the original service catalog before narrowing it" }
        require(views.any { it.first == view }) { "Unregistered view ${view.name}" }
        val eligible = eligibleWrites(view)
        require(eligible.size == 1) { "Expected exactly one @CodeModeWrite on ${view.name}, found ${eligible.size}" }
        return allowWrite(eligible.single(), authorize)
    }

    private fun allowWrite(method: Method, authorize: Predicate<JsonNode>): ServiceCatalog {
        require(views.isNotEmpty()) { "Grant writes on the original service catalog before narrowing it" }
        require(method !in writes) { "Already granted: $method" }
        return ServiceCatalog(views, writes + (method to authorize))
    }

    internal fun invoke(operation: String, args: JsonNode, isWrite: Boolean = false): Reply =
        invoke(operation, args, isWrite) { true }

    internal fun invoke(
        operation: String, args: JsonNode, isWrite: Boolean, enter: () -> Boolean,
    ): Reply = bindings[operation]?.takeIf { it.function.isWrite == isWrite }?.invoke(args, enter) ?: Reply.Denied

    // Even a catalog with no active writes may retain views that can issue grants.
    internal fun readOnly() = projected(bindings.values.filterNot { it.function.isWrite })

    /** Filter existing bindings so a receiver cannot reintroduce unselected methods or new grants. */
    internal fun select(services: Array<out Any>): ServiceCatalog {
        val available = bindings.values.filter { it.function.service !in metadataNamespaces }
        require(services.all { bean -> available.any { it.bean === bean } }) { "Service outside the programming environment" }
        return projected(available.filter { binding -> services.any { it === binding.bean } })
    }

    /** Exact declared methods of current bindings. Only the metadata adapters may filter rows of their lists. */
    internal fun operations(methods: Set<KFunction<*>>) = projected(methods.map { reference ->
        val method = declaredMethod(reference)
        services().singleOrNull { it.method == method }
            ?: throw IllegalArgumentException("Unknown, ungranted or ambiguous operation $method")
    })

    /** Exact registered declaring views. An implementation or proxy class never stands in for its interfaces. */
    internal fun views(types: Set<Class<*>>) = projected(types.flatMap { type ->
        services().filter { it.view == type }.ifEmpty { throw IllegalArgumentException("Unknown view ${type.name}") }
    })

    private fun services() = bindings.values.filter { it.function.service !in metadataNamespaces }

    internal fun metadata(namespace: String, names: Set<String>): ServiceCatalog {
        require(namespace in metadataNamespaces)
        if (names.isEmpty()) return projected(emptyList())
        return when (val view = bindings["$namespace.list"]?.bean) {
            is ActionCatalog -> of(view.select(names))
            is AgentCatalog -> of(view.select(names))
            else -> throw IllegalArgumentException("No registered $namespace catalog")
        }
    }

    /** Once a method is selected, the receiver's other methods cannot return via withServices. */
    internal fun siblingsOf(exact: ServiceCatalog): Set<String> = bindings.values.filter { candidate ->
        candidate.function.operation !in exact.bindings && exact.bindings.values.any { it.bean === candidate.bean }
    }.mapTo(mutableSetOf()) { it.function.operation }

    internal fun excluding(removed: Set<String>): ServiceCatalog =
        if (removed.isEmpty()) this else projected(bindings.filterKeys { it !in removed }.values.toList())

    companion object {
        private val metadataNamespaces = setOf("actions", "agents")

        private fun projected(bindings: List<Binding>) = ServiceCatalog(emptyList(), selected = bindings)

        internal fun combine(catalogs: Collection<ServiceCatalog>) = projected(catalogs.flatMap { it.bindings.values }.distinct())

        /** Look up annotations without initializing unrelated FactoryBeans to infer their product types. */
        @JvmStatic
        fun discover(context: ApplicationContext): ServiceCatalog {
            val services = context.getBeanNamesForType(Any::class.java, true, false)
                .filter { context.findAnnotationOnBean(it, CodeModeService::class.java, false) != null }
                .map { context.getBean(it) }
            return ServiceCatalog(services.flatMap { views(it, includeMethodOnly = false) })
        }

        /** Select only the named views, even when a bean implements several service interfaces. */
        @JvmStatic
        fun from(context: ApplicationContext, vararg views: Class<*>): ServiceCatalog =
            ServiceCatalog(views.map { it to context.getBean(it) })

        /** Select annotated methods on these exact receivers. */
        @JvmStatic
        fun of(vararg beans: Any): ServiceCatalog =
            ServiceCatalog(beans.flatMap { views(it, includeMethodOnly = true) })

        private fun eligibleWrites(view: Class<*>) = view.declaredMethods
            .filter { !it.isBridge && !it.isSynthetic && it.isAnnotationPresent(CodeModeWrite::class.java) }

        /** Only an unbound reference names a declared method without choosing a receiver. */
        private fun declaredMethod(reference: KFunction<*>): Method {
            require(reference.instanceParameter != null && reference.extensionReceiverParameter == null) {
                "Use an unbound method reference such as Type::method, not $reference"
            }
            val method = requireNotNull(reference.javaMethod) { "Not a method: $reference" }
            require(!Modifier.isStatic(method.modifiers)) { "Not an instance method: $method" }
            return method
        }

        private fun views(bean: Any, includeMethodOnly: Boolean): List<Pair<Class<*>, Any>> {
            val views = mutableSetOf<Class<*>>()
            fun visit(type: Class<*>) {
                val included = includeMethodOnly || type.isAnnotationPresent(CodeModeService::class.java)
                if (included && type.declaredMethods.any {
                        !it.isSynthetic && !it.isBridge &&
                            (it.isAnnotationPresent(CodeModeRead::class.java) || it.isAnnotationPresent(CodeModeWrite::class.java))
                    }) views += type
                type.interfaces.forEach(::visit)
            }
            val type = ClassUtils.getUserClass(AopUtils.getTargetClass(bean))
            visit(type)
            ClassUtils.getAllInterfacesForClass(bean.javaClass).forEach(::visit)
            require(views.isNotEmpty()) { "No code mode operations on ${type.name} or its interfaces" }
            return views.map { it to bean }
        }
    }
}

private class Binding(
    service: CodeModeService, val bean: Any, val method: Method, target: Method,
    private val authorizeWrite: Predicate<JsonNode>?,
) {
    /** The registered view, never the proxy or implementation class. */
    val view: Class<*> = method.declaringClass
    private val invocable: Method
    private val arguments: List<WireType>
    private val result: WireType
    val function: ServiceFunction

    init {
        val read = method.getAnnotation(CodeModeRead::class.java)
        val write = method.getAnnotation(CodeModeWrite::class.java)
        val description = (read?.description ?: write?.description).orEmpty().ifBlank { method.name }
        val budget = read?.maxCalls ?: requireNotNull(write).maxCalls
        require(description.isNotBlank() && budget > 0) { "Invalid script operation on $method" }
        require(Modifier.isPublic(method.modifiers) && !Modifier.isStatic(method.modifiers) && !method.isVarArgs) {
            "Expected a public instance method with fixed arguments: $method"
        }
        val declarations = listOf(method, target)
        val hasWrite = declarations.any { AnnotatedElementUtils.hasAnnotation(it, CodeModeWrite::class.java) }
        val hasRead = declarations.any { AnnotatedElementUtils.hasAnnotation(it, CodeModeRead::class.java) }
        require(hasRead != hasWrite && hasWrite == (authorizeWrite != null)) { "Conflicting read and write on $method" }
        require(!AopUtils.isCglibProxy(bean) || !Modifier.isFinal(target.modifiers)) { "Cannot advise final method $target" }
        // Read the implementation's annotations and parameter names, but dispatch through the proxy.
        invocable = try {
            AopUtils.selectInvocableMethod(method, bean.javaClass)
        } catch (e: IllegalStateException) {
            throw IllegalArgumentException("Receiver does not expose $method", e)
        }
        require(Modifier.isPublic(invocable.declaringClass.modifiers)) { "Inaccessible method $invocable" }
        val kotlin = if (method.declaringClass.isAnnotationPresent(Metadata::class.java)) {
            requireNotNull(method.kotlinFunction) { "Unsupported Kotlin method $method" }.also {
                require(it.visibility == KVisibility.PUBLIC && !it.isSuspend &&
                        it.valueParameters.size == method.parameterCount) { "Unsupported Kotlin method $method" }
                require(it.returnType.nonNullable() && it.valueParameters.all { p -> p.type.nonNullable() }) {
                    "Nullable types are unsupported on $method"
                }
            }
        } else {
            require(!method.nullable() && !method.annotatedReturnType.nullable() &&
                method.parameters.none { it.nullable() || it.annotatedType.nullable() }) {
                "Nullable types are unsupported on $method"
            }
            null
        }
        arguments = method.genericParameterTypes.map { WireType.of(it) }
        result = WireType.of(method.genericReturnType)
        val parameters = method.parameters.mapIndexed { index, param ->
            val annotation = param.getAnnotation(CodeModeParam::class.java)
            val name = annotation?.name?.takeIf { it.isNotEmpty() } ?: kotlin?.valueParameters?.get(index)?.name
                ?: param.name.takeIf { param.isNamePresent }
                ?: throw IllegalArgumentException("Use @CodeModeParam or compile with -parameters for $method")
            ServiceParameter(identifier(name), arguments[index].signature, annotation?.description.orEmpty())
        }
        require(parameters.distinctBy { it.name }.size == parameters.size) { "Duplicate parameter on $method" }
        function = ServiceFunction(service.name, service.description, identifier(method.name), description,
            java.util.List.copyOf(parameters), result.signature, budget, hasWrite,
            (read?.returns ?: write?.returns).orEmpty())
    }

    fun invoke(args: JsonNode, enter: () -> Boolean): Reply {
        val refusal = if (function.isWrite) Reply.NotDispatched else Reply.Denied
        if (!args.isObject || args.size() != arguments.size) return refusal
        val values = function.parameters.mapIndexed { i, parameter ->
            val node = args.get(parameter.name) ?: return refusal
            arguments[i].decodeOrNull(node) ?: return refusal
        }
        // Each decision sees the arguments dispatched, independent of edits made by a previous check.
        fun granted() = authorizeWrite == null || SpringAuthorization.allows { authorizeWrite.test(args.deepCopy()) }
        if (!granted()) return Reply.AuthorizationDenied(DenialPhase.BEFORE_INVOCATION)
        if (!enter()) return refusal
        return SpringAuthorization.invoke(bean, invocable, values.toTypedArray()) { value ->
            if (!granted()) Reply.AuthorizationDenied(DenialPhase.AFTER_INVOCATION)
            else Reply.Released(result.encode(checkNotNull(value) { "Null result from ${function.operation}" }))
        }
    }
}

private fun KType.nonNullable(): Boolean = !isMarkedNullable && arguments.all { it.type?.nonNullable() == true }

private val validName = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val reserved = """
    break case catch class const continue debugger default delete do else enum export extends false finally for
    function if implements import in instanceof interface let new null package private protected public return
    static super switch this throw true try typeof var void while with yield await arguments eval undefined
    main host input constructor __proto__ prototype Object JSON Array Number String Boolean Date RegExp Error
    Math NaN Infinity Function Promise Map Set Symbol toString valueOf hasOwnProperty
""".trim().split(Regex("\\s+")).toSet()

private fun identifier(name: String): String {
    require(validName.matches(name) && name !in reserved) { "Invalid or reserved script identifier '$name'" }
    return name
}
