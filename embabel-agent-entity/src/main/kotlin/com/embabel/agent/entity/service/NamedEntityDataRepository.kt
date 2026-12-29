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
package com.embabel.agent.entity.service

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.core.DomainType
import com.embabel.agent.core.JvmType
import com.embabel.agent.entity.filter.matchesEntityFilter
import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.entity.model.NamedEntityData
import com.embabel.agent.entity.model.Relationship
import com.embabel.agent.entity.model.RelationshipDirection
import com.embabel.agent.entity.model.RelationshipNavigator
import com.embabel.agent.filter.PropertyFilter
import com.embabel.agent.rag.filter.EntityFilter
import com.embabel.agent.rag.model.Retrievable
import com.embabel.agent.rag.service.CoreSearchOperations
import com.embabel.agent.rag.service.FilteringTextSearch
import com.embabel.agent.rag.service.FilteringVectorSearch
import com.embabel.agent.rag.service.FinderOperations
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import tools.jackson.databind.ObjectMapper

/**
 * Named relationship that may have properties.
 */
data class RelationshipData(
    val name: String,
    val properties: Map<String, Any> = emptyMap(),
)

/**
 * Simple storage interface for named entities.
 *
 * Implementations may use different backends (in-memory, database, vector store, graph database).
 *
 * Supports typed hydration via [findTypedById] and [findByDomainType] when entities
 * have a [NamedEntityData.linkedDomainType] set.
 *
 * Extends [FilteringVectorSearch] and [FilteringTextSearch] to support native metadata filtering
 * when available, otherwise falls back to post-filtering.
 */
interface NamedEntityDataRepository : CoreSearchOperations, FinderOperations, FilteringVectorSearch,
    FilteringTextSearch, RelationshipNavigator {

    /**
     * ObjectMapper for hydrating entities to typed JVM instances.
     */
    val objectMapper: ObjectMapper

    /**
     * Data dictionary for [findEntityById].
     * Enables finding entities by ID and automatically creating
     * instances implementing all matching interfaces based on entity labels.
     */
    val dataDictionary: DataDictionary

    /**
     * Create a context-scoped view of this repository,
     * if possible. This implementation does nothing.
     *
     * Only returns entities that are mentioned in propositions belonging to the specified context.
     * Uses the relationship pattern: Entity <-[:MENTIONS]- Proposition
     *
     * Example:
     * ```kotlin
     * val userScoped = repo.inContext(user.contextId)
     * val contacts = userScoped.findByLabel("Contact") // Only contacts mentioned by this user
     * ```
     *
     * @param contextId The context ID to scope queries to
     * @return A narrowed repository that only returns entities mentioned in the context
     */
    fun withContextScope(contextId: String): NamedEntityDataRepository {
        throw UnsupportedOperationException("Context scoping is not supported by this repository implementation")
    }

    /**
     * Save an entity. If an entity with the same ID exists, it will be replaced.
     * @return The saved entity (may have updated fields like timestamps)
     */
    fun save(entity: NamedEntityData): NamedEntityData

    /**
     * Find an entity by its ID.
     */
    fun findById(id: String): NamedEntityData?

    fun vectorSearch(
        request: TextSimilaritySearchRequest,
        metadataFilter: PropertyFilter? = null,
        entityFilter: EntityFilter? = null,
    ): List<SimilarityResult<NamedEntityData>>

    /**
     * Performs full-text search using Lucene query syntax.
     * Not all implementations will support all capabilities (such as fuzzy matching).
     * However, the use of quotes for phrases and + / - for required / excluded terms should be widely supported.
     *
     * The "query" field of request supports the following syntax:
     *
     * ## Basic queries
     * - `machine learning` - matches documents containing either term (implicit OR)
     * - `+machine +learning` - both terms required (AND)
     * - `"machine learning"` - exact phrase match
     *
     * ## Modifiers
     * - `+term` - term must appear
     * - `-term` - term must not appear
     * - `term*` - prefix wildcard
     * - `term~` - fuzzy match (edit distance)
     * - `term~0.8` - fuzzy match with similarity threshold
     *
     * ## Query Field Examples
     * ```
     * // Find chunks mentioning either kotlin or java
     * "kotlin java"
     *
     * // Find chunks with both "error" and "handling"
     * "+error +handling"
     *
     * // Find exact phrase
     * "\"null pointer exception\""
     *
     * // Find "test" but exclude "unit"
     * "+test -unit"
     * ```
     *
     * @param request the text similarity search request
     * @param metadataFilter optional metadata filter to apply
     * @param entityFilter optional entity filter to apply
     * @return matching results ranked by BM25 relevance score
     */
    fun textSearch(
        request: TextSimilaritySearchRequest,
        metadataFilter: PropertyFilter? = null,
        entityFilter: EntityFilter? = null,
    ): List<SimilarityResult<NamedEntityData>>

    /**
     * Notes on how much Lucene syntax is supported by this implementation
     * to help LLMs and users craft effective queries.
     */
    override val luceneSyntaxNotes: String

    // === SearchOperations interface implementations ===

    /**
     * Check if this repository supports a given type name.
     * Uses the [dataDictionary] to determine supported types.
     *
     * @param type the type name (typically the simple class name)
     * @return true if the type is in the data dictionary
     */
    override fun supportsType(type: String): Boolean =
        dataDictionary.jvmTypes.any { it.ownLabel == type }

    /**
     * Perform typed vector search, returning results hydrated to the specified type.
     * Type must implement [NamedEntity] for hydration to succeed.
     *
     * For types with native store mappings (e.g., @NodeFragment classes), uses
     * [nativeFinder] instead of Jackson hydration to preserve proper field mappings.
     *
     * @param request the search request
     * @param clazz the target type for hydration
     * @return list of similarity results with hydrated instances
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : Retrievable> vectorSearch(
        request: TextSimilaritySearchRequest,
        clazz: Class<T>,
    ): List<SimilarityResult<T>> {
        if (!NamedEntity::class.java.isAssignableFrom(clazz)) {
            return emptyList()
        }
        val namedEntityClass = clazz as Class<out NamedEntity>
        return vectorSearch(request, metadataFilter = null, entityFilter = null).mapNotNull { similarityResult ->
            // Try native first, fall back to generic hydration on null or exception
            val typed: NamedEntity? = try {
                nativeFinder.findById(similarityResult.match.id, namedEntityClass)
            } catch (_: Exception) {
                null
            } ?: similarityResult.match.toTypedInstance(objectMapper, namedEntityClass, this)
            typed?.let { SimilarityResult(it as T, similarityResult.score) }
        }
    }

    /**
     * Perform typed text search, returning results hydrated to the specified type.
     * Type must implement [NamedEntity] for hydration to succeed.
     *
     * For types with native store mappings (e.g., @NodeFragment classes), uses
     * [nativeFinder] instead of Jackson hydration to preserve proper field mappings.
     *
     * @param request the search request
     * @param clazz the target type for hydration
     * @return list of similarity results with hydrated instances
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : Retrievable> textSearch(
        request: TextSimilaritySearchRequest,
        clazz: Class<T>,
    ): List<SimilarityResult<T>> {
        if (!NamedEntity::class.java.isAssignableFrom(clazz)) {
            return emptyList()
        }
        val namedEntityClass = clazz as Class<out NamedEntity>
        return textSearch(request, metadataFilter = null, entityFilter = null).mapNotNull { similarityResult ->
            // Try native first, fall back to generic hydration on null or exception
            val typed: NamedEntity? = try {
                nativeFinder.findById(similarityResult.match.id, namedEntityClass)
            } catch (_: Exception) {
                null
            } ?: similarityResult.match.toTypedInstance(objectMapper, namedEntityClass, this)
            typed?.let { SimilarityResult(it as T, similarityResult.score) }
        }
    }

    /**
     * Perform typed vector search with property filtering.
     * Delegates to the entity-specific [vectorSearch] method with filters.
     *
     * For types with native store mappings (e.g., @NodeFragment classes), uses
     * [nativeFinder] instead of Jackson hydration to preserve proper field mappings.
     *
     * @param request the search request
     * @param clazz the target type for hydration
     * @param metadataFilter metadata filter to apply
     * @param entityFilter property filter to apply
     * @return list of similarity results with hydrated instances
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : Retrievable> vectorSearchWithFilter(
        request: TextSimilaritySearchRequest,
        clazz: Class<T>,
        metadataFilter: PropertyFilter?,
        entityFilter: EntityFilter?,
    ): List<SimilarityResult<T>> {
        if (!NamedEntity::class.java.isAssignableFrom(clazz)) {
            return emptyList()
        }
        val namedEntityClass = clazz as Class<out NamedEntity>
        return vectorSearch(request, metadataFilter, entityFilter).mapNotNull { similarityResult ->
            // Try native first, fall back to generic hydration on null or exception
            val typed: NamedEntity? = try {
                nativeFinder.findById(similarityResult.match.id, namedEntityClass)
            } catch (_: Exception) {
                null
            } ?: similarityResult.match.toTypedInstance(objectMapper, namedEntityClass, this)
            typed?.let { SimilarityResult(it as T, similarityResult.score) }
        }
    }

    /**
     * Perform typed text search with property filtering.
     * Delegates to the entity-specific [textSearch] method with filters.
     *
     * For types with native store mappings (e.g., @NodeFragment classes), uses
     * [nativeFinder] instead of Jackson hydration to preserve proper field mappings.
     *
     * @param request the search request
     * @param clazz the target type for hydration
     * @param metadataFilter metadata filter to apply
     * @param entityFilter property filter to apply
     * @return list of similarity results with hydrated instances
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : Retrievable> textSearchWithFilter(
        request: TextSimilaritySearchRequest,
        clazz: Class<T>,
        metadataFilter: PropertyFilter?,
        entityFilter: EntityFilter?,
    ): List<SimilarityResult<T>> {
        if (!NamedEntity::class.java.isAssignableFrom(clazz)) {
            return emptyList()
        }
        val namedEntityClass = clazz as Class<out NamedEntity>
        return textSearch(request, metadataFilter, entityFilter).mapNotNull { similarityResult ->
            // Try native first, fall back to generic hydration on null or exception
            val typed: NamedEntity? = try {
                nativeFinder.findById(similarityResult.match.id, namedEntityClass)
            } catch (_: Exception) {
                null
            } ?: similarityResult.match.toTypedInstance(objectMapper, namedEntityClass, this)
            typed?.let { SimilarityResult(it as T, similarityResult.score) }
        }
    }

    /**
     * Find an entity by ID and hydrate to the specified type.
     * Type must implement [NamedEntity] for lookup to succeed.
     *
     * @param id the entity ID
     * @param clazz the target type
     * @return the hydrated instance, or null if not found
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T> findById(id: String, clazz: Class<T>): T? {
        if (!NamedEntity::class.java.isAssignableFrom(clazz)) {
            return null
        }
        return findTypedById(id, clazz as Class<out NamedEntity>) as T?
    }

    /**
     * Find an entity by ID and type name.
     * Uses the [dataDictionary] to resolve the type name to a class.
     *
     * @param id the entity ID
     * @param type the type name (typically the simple class name)
     * @return the hydrated instance, or null if not found or type not supported
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : Retrievable> findById(id: String, type: String): T? {
        val jvmType = dataDictionary.jvmTypes.find { it.ownLabel == type }
            ?: return null
        return findById(id, jvmType.clazz) as T?
    }

    /**
     * Save multiple entities.
     * @return The saved entities
     */
    fun saveAll(entities: Collection<NamedEntityData>): List<NamedEntityData> =
        entities.map { save(it) }

    /**
     * Update an existing entity. Fails if entity doesn't exist.
     * Use this when you want to ensure you're updating, not creating.
     * @return The updated entity
     * @throws NoSuchElementException if entity with given ID doesn't exist
     */
    fun update(entity: NamedEntityData): NamedEntityData {
        findById(entity.id) ?: throw NoSuchElementException("Entity not found: ${entity.id}")
        return save(entity)
    }

    /**
     * Create a relationship between two retrievables (entities, chunks, etc.).
     * For example, linking a Chunk to the NamedEntity it mentions.
     * Note: This always creates a new relationship. Use [mergeRelationship] to avoid duplicates.
     */
    fun createRelationship(a: RetrievableIdentifier, b: RetrievableIdentifier, relationship: RelationshipData)

    /**
     * Merge a relationship between two retrievables (entities, chunks, etc.).
     * If a relationship of the same type already exists between the two entities,
     * it will be updated with the new properties. Otherwise, a new relationship is created.
     *
     * Use this instead of [createRelationship] when you want to avoid duplicate relationships.
     *
     * @param a The source entity identifier
     * @param b The target entity identifier
     * @param relationship The relationship data (type and properties)
     */
    fun mergeRelationship(a: RetrievableIdentifier, b: RetrievableIdentifier, relationship: RelationshipData) {
        // Idempotent default: create the edge only if one of this type to `b` doesn't
        // already exist, so re-running a projection can't accumulate duplicate edges.
        // Composes existing primitives (findRelated + createRelationship), so it adds no
        // contract and — unlike the old bare-createRelationship fallback — cannot silently
        // duplicate. It does NOT update properties on an already-existing edge: the base
        // interface exposes no edge-mutation primitive, so implementations that store edge
        // properties (e.g. DrivineNamedEntityDataRepository, via MERGE ... SET) override
        // this for a full upsert. Making the in-memory double store edge properties + do a
        // real merge is tracked separately (see notes/followups.md).
        val exists = findRelated(a, relationship.name, RelationshipDirection.OUTGOING).any { it.id == b.id }
        if (!exists) createRelationship(a, b, relationship)
    }

    /**
     * Find entities related to the given entity via a named relationship.
     *
     * This method is used by [NamedEntityInvocationHandler][com.embabel.agent.entity.model.NamedEntityInvocationHandler]
     * to support lazy loading of relationships marked with [@Relationship][Relationship].
     *
     * Example:
     * ```kotlin
     * // Find all pets owned by person "person-1"
     * val pets = repository.findRelated(RetrievableIdentifier("person-1", "Person"), "OWNS", RelationshipDirection.OUTGOING)
     * ```
     *
     * @param source identifier for the source entity (id + type)
     * @param relationshipName the relationship type/name (e.g., "EMPLOYED_BY", "OWNS")
     * @param direction the direction of traversal
     * @return list of related entity data, or empty list if none found
     */
    override fun findRelated(
        source: RetrievableIdentifier,
        relationshipName: String,
        direction: RelationshipDirection,
    ): List<NamedEntityData>

    /**
     * Find a single entity related to the given entity via a named relationship.
     *
     * This is a convenience method for relationships expected to have at most one target.
     * If multiple targets exist, returns the first one found.
     *
     * @param source identifier for the source entity (id + type)
     * @param relationshipName the relationship type/name
     * @param direction the direction of traversal
     * @return the related entity data, or null if none found
     */
    fun findRelatedSingle(
        source: RetrievableIdentifier,
        relationshipName: String,
        direction: RelationshipDirection = RelationshipDirection.OUTGOING,
    ): NamedEntityData? = findRelated(source, relationshipName, direction).firstOrNull()

    /**
     * Delete an entity by ID.
     * @return true if the entity was deleted, false if it didn't exist
     */
    fun delete(id: String): Boolean

    /**
     * Find all entities with a specific label.
     * @param label The label to search for (e.g., "Person", "Organization")
     */
    fun findByLabel(label: String): List<NamedEntityData>

    /**
     * Find entities with a specific label, optionally filtered by property constraints.
     *
     * @param label The label to search for (e.g., "Person", "Organization")
     * @param filter Optional property filter to apply to matching entities
     * @return list of matching entities
     */
    fun find(label: String, filter: PropertyFilter? = null): List<NamedEntityData> {
        val candidates = findByLabel(label)
        return if (filter != null) {
            candidates.filter { it.matchesEntityFilter(filter) }
        } else {
            candidates
        }
    }

    /**
     * Find entities matching any of the specified labels, optionally filtered by property constraints.
     *
     * @param labels The labels to search for (matches entities with any of the labels)
     * @param filter Optional property filter to apply to matching entities
     * @return list of matching entities (deduplicated by ID)
     */
    fun find(labels: EntityFilter.HasAnyLabel, filter: PropertyFilter? = null): List<NamedEntityData> {
        val candidates = labels.labels
            .flatMap { findByLabel(it) }
            .distinctBy { it.id }
        return if (filter != null) {
            candidates.filter { it.matchesEntityFilter(filter) }
        } else {
            candidates
        }
    }

    // === Native store strategy ===

    /**
     * Strategy for native store lookups (e.g., JPA, Drivine).
     *
     * Implementations can provide a [NativeFinder] to bypass generic label-based lookup
     * for certain types. The finder is tried first; null results fall back to generic lookup.
     *
     * Defaults to [NativeFinder.NONE], which always returns null.
     */
    val nativeFinder: NativeFinder get() = NativeFinder.NONE

    // === Typed hydration methods ===

    /**
     * Find an entity by ID and type, then hydrate to a typed JVM instance.
     *
     * First tries [nativeFinder] for native store mappings, then falls back to
     * generic label-based lookup with hydration.
     *
     * IDs are scoped by type, so the same ID can exist for different types.
     * Uses the type's simple name as a label filter.
     *
     * Note: This works even if [NamedEntityData.linkedDomainType] was not set when storing,
     * as long as the labels match and properties are compatible with the target type.
     *
     * @param id the entity ID
     * @param type the target class (must implement [NamedEntity])
     * @return the hydrated instance, or null if not found or hydration fails
     */
    fun <T : NamedEntity> findTypedById(id: String, type: Class<T>): T? {
        // Try native store first - accept null or exception as "not supported"
        try {
            nativeFinder.findById(id, type)?.let { return it }
        } catch (_: Exception) {
            // Native store doesn't support this type, fall back to generic lookup
        }

        // Fall back to generic lookup
        val jvmType = JvmType(type)
        return findByLabel(jvmType.ownLabel)
            .find { it.id == id }
            ?.toTypedInstance(objectMapper, type, this)
    }

    /**
     * Find all entities matching a [DomainType] (by label) and hydrate them.
     *
     * Uses [DomainType.ownLabel] for label matching.
     * Requires [NamedEntityData.linkedDomainType] to be set for hydration.
     *
     * @return list of hydrated instances (entities that fail hydration are filtered out)
     * @see findAll for type-based hydration without requiring linkedDomainType
     */
    fun <T : NamedEntity> findByDomainType(type: DomainType): List<T> =
        findByLabel(type.ownLabel).mapNotNull { it.toTypedInstance(objectMapper) }

    /**
     * Find all entities of a given class and hydrate them.
     *
     * First tries [nativeFinder] for native store mappings, then falls back to
     * generic label-based lookup with hydration.
     *
     * Note: This works even if [NamedEntityData.linkedDomainType] was not set when storing,
     * as long as the labels match and properties are compatible with the target type.
     *
     * @param type the target class (must implement [NamedEntity])
     * @return list of hydrated instances
     */
    fun <T : NamedEntity> findAll(type: Class<T>): List<T> {
        // Try native store first - accept null or exception as "not supported"
        try {
            nativeFinder.findAll(type)?.let { return it }
        } catch (_: Exception) {
            // Native store doesn't support this type, fall back to generic lookup
        }

        // Fall back to generic lookup
        val jvmType = JvmType(type)
        return findByLabel(jvmType.ownLabel).mapNotNull { it.toTypedInstance(objectMapper, type, this) }
    }

    /**
     * Find all entities matching a [DomainType] without hydration.
     *
     * Useful when you need the raw entity data or when working with [DynamicType][com.embabel.agent.core.DynamicType].
     */
    fun findEntityDataByDomainType(type: DomainType): List<NamedEntityData> =
        findByLabel(type.ownLabel)

    /**
     * Find an entity by ID and create an instance implementing all matching interfaces.
     *
     * This method:
     * 1. Finds the entity by ID
     * 2. If not found, returns null
     * 3. Matches the entity's labels against the provided candidate interfaces
     * 4. Creates an instance implementing all matching interfaces
     *
     * Example:
     * ```java
     * // Entity has labels ["Person", "Manager", "__Entity__"]
     * NamedEntity result = repository.findById(
     *     "emp-1",
     *     Person.class, Manager.class, Employee.class
     * );
     * // result implements Person and Manager (matching labels)
     * // Employee is not included (no matching label)
     * Person person = (Person) result;
     * Manager manager = (Manager) result;
     * ```
     *
     * @param id the entity ID
     * @param candidateInterfaces interfaces to check against entity labels
     * @return an instance implementing matching interfaces, or null if not found or no interfaces match
     */
    fun findById(id: String, vararg candidateInterfaces: Class<out NamedEntity>): NamedEntity? {
        val entity = findById(id) ?: return null
        val entityLabels = entity.labels()

        // Filter to interfaces whose simple name matches an entity label
        val matchingInterfaces = candidateInterfaces.filter { iface ->
            entityLabels.contains(iface.simpleName)
        }

        if (matchingInterfaces.isEmpty()) {
            return null
        }

        return entity.toInstance(*matchingInterfaces.toTypedArray())
    }

    /**
     * Find an entity by ID and create an instance implementing all matching interfaces
     * from the [dataDictionary].
     *
     * This method uses the configured [dataDictionary] to determine which interfaces
     * the returned instance should implement, based on matching entity labels to
     * JVM type labels.
     *
     * Example:
     * ```kotlin
     * // Configure repository with data dictionary
     * val dictionary = DataDictionary.fromClasses(Person::class.java, Manager::class.java)
     * repository.dataDictionary = dictionary
     *
     * // Entity has labels ["Person", "Manager", "__Entity__"]
     * val result = repository.findEntityById("emp-1")
     * // result implements both Person and Manager
     * val person = result as Person
     * val manager = result as Manager
     * ```
     *
     * @param id the entity ID
     * @return a `NamedEntity` view of the row, in order of preference:
     *  - typed native instance (Jackson-hydrated via [nativeFinder]) when one of the
     *    matching JVM types loads cleanly,
     *  - a JDK proxy implementing every matching interface type,
     *  - the raw [NamedEntityData] row itself when neither typed path succeeds
     *    (e.g. all matching types are concrete classes whose constructor
     *    requires fields the stored row doesn't have).
     *
     *  Returns `null` only when the row genuinely does not exist in the store.
     *  Callers that need a particular typed view should `is`-check the result;
     *  the fallback `NamedEntityData` correctly implements `NamedEntity` so
     *  `name`, `labels()`, `description`, and `properties` remain queryable
     *  even when typed hydration is impossible.
     */
    @Suppress("UNCHECKED_CAST")
    fun findEntityById(id: String): NamedEntity? {
        // Genuine "no row in the store" — the only case where null is correct.
        val entity = findById(id) ?: return null
        val entityLabels = entity.labels()

        // Find all JVM types whose labels intersect with entity labels.
        val matchingTypes = dataDictionary.jvmTypes.filter { jvmType ->
            jvmType.labels.any { label -> entityLabels.contains(label) }
        }

        // Try native store first for each matching type - accept exception as
        // "not supported" (typically Jackson hydration failure for partial rows).
        for (jvmType in matchingTypes) {
            val clazz = jvmType.clazz as Class<out NamedEntity>
            try {
                nativeFinder.findById(id, clazz)?.let { return it }
            } catch (_: Exception) {
                // Native store doesn't support this type; continue.
            }
        }

        // Fall back to a proxy implementing all matching INTERFACE types.
        // JDK proxies cannot implement concrete classes — filter accordingly.
        // Also require the interface to actually extend NamedEntity: a row's
        // labels can match interface types that DON'T (e.g. a user node carrying
        // `:User` / `:StoredUser`). Proxying those and casting to NamedEntity in
        // toInstance() throws ClassCastException. Excluding them falls through to
        // the raw-row return below — strictly safer, and the `as Class<out
        // NamedEntity>` map is now sound.
        val interfaces = matchingTypes
            .filter { it.clazz.isInterface && NamedEntity::class.java.isAssignableFrom(it.clazz) }
            .map { it.clazz as Class<out NamedEntity> }
            .toTypedArray()
        if (interfaces.isNotEmpty()) {
            return entity.toInstance(*interfaces)
        }

        // Last-resort fallback. The row exists, the data dictionary knows
        // some matching types, but every matching type is a concrete class
        // that we couldn't Jackson-hydrate AND there's no interface to
        // proxy over. Returning the raw `NamedEntityData` keeps `name`,
        // `description`, `labels()`, and `properties` available — strictly
        // more useful than dropping the row entirely. Callers that need a
        // specific typed view will fail their `is` check; the truth of
        // "row exists but typed reconstruction was not possible" is now
        // observable instead of silently null.
        return entity
    }
}
