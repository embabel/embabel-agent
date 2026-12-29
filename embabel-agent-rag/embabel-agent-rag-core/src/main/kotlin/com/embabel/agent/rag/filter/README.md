# RAG Filtering

This package provides filter expressions for RAG (Retrieval-Augmented Generation) searches.

## Filter Hierarchy

```
PropertyFilter (sealed interface)
├── Eq, Ne, Gt, Gte, Lt, Lte  - Comparison filters
├── In, Nin                    - List membership filters
├── Contains                   - Substring match filter
├── And, Or, Not              - Logical combinators
└── LabelFilter (sealed interface, extends PropertyFilter)
    └── HasAnyLabel           - Label-based entity filtering
```

## PropertyFilter

`PropertyFilter` is designed for filtering on map-based properties:
- **Metadata filtering**: Applied to `Datum.metadata` map
- **Property filtering**: Applied to `NamedEntityData.properties` map

### Usage

```kotlin
import com.embabel.agent.rag.filter.PropertyFilter.Companion.*

// Simple equality
val ownerFilter = eq("owner", "alice")

// Numeric comparison
val scoreFilter = gte("score", 0.8)

// List membership
val statusFilter = `in`("status", listOf("active", "pending"))

// Fluent combination
val combined = (eq("owner", "alice") and gte("score", 0.8)) or eq("role", "admin")

// Negation
val excluded = !eq("status", "deleted")
```

## LabelFilter

`LabelFilter` (in `embabel-agent-data`, `com.embabel.agent.data.filter`) extends `PropertyFilter` to filter on the labels of a `Datum`.

### HasAnyLabel

Filters entities that have at least one of the specified labels:

```kotlin
import com.embabel.agent.data.filter.LabelFilter
import com.embabel.agent.rag.filter.PropertyFilter.Companion.eq
import com.embabel.agent.rag.filter.PropertyFilter.Companion.gte

// Filter by single label
val personFilter = LabelFilter.hasAnyLabel("Person")

// Filter by multiple labels (OR semantics - entity must have ANY of these labels)
val entityFilter = LabelFilter.hasAnyLabel("Person", "Organization")

// Combine HasAnyLabel with property filters using fluent API
val simpleCombo = LabelFilter.hasAnyLabel("Person") and eq("status", "active")

// Multiple conditions
val complexFilter = LabelFilter.hasAnyLabel("Person") and
    eq("status", "active") and
    gte("score", 0.8)

// OR combinations
val orFilter = LabelFilter.hasAnyLabel("Person") or eq("fallback", true)

// With negation
val notDeleted = LabelFilter.hasAnyLabel("Person") and !eq("status", "deleted")

// Complex grouping
val accessFilter = (LabelFilter.hasAnyLabel("Person", "Employee") and eq("active", true)) or
    eq("role", "admin")
```

Since `LabelFilter` extends `PropertyFilter`, all filter types share the same `and`, `or`, `not` operators and can be freely combined.

## Using Filters in Searches

### With NamedEntityDataRepository

```kotlin
// Vector search with entity filtering
val results = repository.vectorSearch(
    request = TextSimilaritySearchRequest("query", 0.7, 10),
    metadataFilter = PropertyFilter.eq("source", "news"),
    labelFilter = LabelFilter.hasAnyLabel("Person")
)

// Text search with entity filtering
val results = repository.textSearch(
    request = TextSimilaritySearchRequest("John", 0.5, 10),
    labelFilter = LabelFilter.hasAnyLabel("Person", "Employee")
)
```

### With ToolishRag

```kotlin
import com.embabel.agent.data.filter.LabelFilter

val rag = ToolishRag(
    name = "people-search",
    description = "Search for people",
    searchOperations = repository,
    metadataFilter = PropertyFilter.eq("tenant", tenantId),
    entityFilter = LabelFilter.hasAnyLabel("Person")
)
```

## In-Memory Filtering

When search backends don't support native filtering, `EntityPropertyFilter` (in `embabel-agent-entity`) provides
fallback filtering:

```kotlin
import com.embabel.agent.entity.filter.EntityPropertyFilter

// Filter results in memory
val filtered = EntityPropertyFilter.filterResults(
    results,
    metadataFilter = PropertyFilter.eq("source", "news"),
    entityFilter = LabelFilter.hasAnyLabel("Person")
)
```

Entity filters apply only to `NamedEntityData`. Non-entity results such as chunks pass through unchanged, which allows
the same filter to be used for searches that return both chunks and entities.

## Entity-only results

Set `entitiesOnly` with an entity filter when a mixed search should exclude chunks:

```kotlin
val rag = ToolishRag(
    name = "people-search",
    description = "Search for people",
    searchOperations = repository,
    entityFilter = LabelFilter.hasAnyLabel("Person"),
    entitiesOnly = true,
)
```

Result filtering is applied before the final `topK`, using the same inflated-result post-filtering strategy as other
filters when necessary.

## Native Filter Translation

Some backends support native filter translation:
- **Spring AI**: `PropertyFilter.toSpringAiExpression()` translates to Spring AI filter expressions
- **Neo4j**: Backends can translate to Cypher WHERE clauses

Note: `LabelFilter.HasAnyLabel` is typically handled via in-memory filtering as most vector stores don't have native label support.
