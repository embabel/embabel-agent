# Embabel Agent Data

The types for working with data: values that can be retrieved and embedded,
the contracts for searching them, and the filters that narrow a search.

RAG and the entity SPI (the interface an entity store implements, in
`embabel-agent-entity`) both build on these types. They live in a module of
their own so that code which only searches or filters data needs nothing else,
and so that neither RAG nor entities has to depend on the other to share them.
This module depends only on `embabel-common-core`. It names no agent, entity or
RAG class.

## Packages

| Package | Main types |
|---|---|
| `com.embabel.agent.data` | `Datum` (an id, a URI, metadata and labels), `Retrievable` (a `Datum` that can be embedded and described), `RetrievableIdentifier` (an id with its type) |
| `com.embabel.agent.data.embedding` | `Embedding` (a `FloatArray`), `Embeddable` (has text to embed), `Embedded` (carries its embedding) |
| `com.embabel.agent.data.search` | `SearchOperations`, `TypeRetrievalOperations`, `FinderOperations`, `VectorSearch`, `FilteringVectorSearch`, `TextSearch`, `FilteringTextSearch`, `CoreSearchOperations`, `TextQueryMode` |
| `com.embabel.agent.data.filter` | `PropertyFilter` (`eq`, `gte`, `in`, `and`, `or`, `not` and the rest), `ObjectFilter` (where other modules add filter types), `LabelFilter` (with `LabelFilter.HasAnyLabel`), `InMemoryPropertyFilter` (tests a filter against a map) |

A store implements the search contracts it can serve. `CoreSearchOperations`
is vector search plus text search. The `Filtering…` contracts take a
`PropertyFilter` on metadata and a `LabelFilter` on labels, which a store
translates to its own query syntax.

## Where it sits

```
embabel-agent-rag-core ──> embabel-agent-entity ──> embabel-agent-data
                                   │                        ^
                                   └─> embabel-agent-api ───┘
```

- `embabel-agent-entity` depends on this module, and so does `embabel-agent-rag-core`.
- `embabel-agent-api` depends on it only for `Embedding`:
  `com.embabel.agent.api.common.Embedding` is an alias of
  `com.embabel.agent.data.embedding.Embedding`.
- This module depends on none of the modules above it. It must not name a class in `com.embabel.agent.api`,
  `com.embabel.agent.entity` or `com.embabel.agent.rag`. A test in rag-core
  (`MovedEntityClassesLoadTest`) checks the class files for this.

## Usage

Build a filter, and pass it to any store that implements `FilteringVectorSearch`:

```kotlin
import com.embabel.agent.data.Retrievable
import com.embabel.agent.data.filter.InMemoryPropertyFilter
import com.embabel.agent.data.filter.LabelFilter
import com.embabel.agent.data.filter.PropertyFilter.Companion.eq
import com.embabel.agent.data.filter.PropertyFilter.Companion.gte
import com.embabel.agent.data.search.FilteringVectorSearch
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest

// The ten best matches with a similarity of at least 0.7,
// among data labelled Person whose metadata says they are active adults
fun <T : Retrievable> searchActivePeople(
    search: FilteringVectorSearch,
    query: String,
    type: Class<T>,
): List<SimilarityResult<T>> =
    search.vectorSearchWithFilter(
        request = TextSimilaritySearchRequest(query, 0.7, 10),
        clazz = type,
        metadataFilter = eq("status", "active") and gte("age", 18),
        labelFilter = LabelFilter.hasAnyLabel("Person"),
    )

// A store with no native filtering can test a filter in memory
val activeAdult = eq("status", "active") and gte("age", 18)
InMemoryPropertyFilter.matches(activeAdult, mapOf("status" to "active", "age" to 30)) // true
```

From Java the factories are static: `PropertyFilter.eq(...)`,
`LabelFilter.hasAnyLabel(...)`.

The [RAG reference](../embabel-agent-docs/src/main/asciidoc/reference/rag/page.adoc)
describes each filter and each search contract in full ("Result Filtering" and
"SearchOperations").

## Coming from 1.5.x

These types used to live in `com.embabel.agent.rag` and `com.embabel.agent.filter`.
The "Migrating from 1.5.x" note under "Named Entities" in the
[RAG reference](../embabel-agent-docs/src/main/asciidoc/reference/rag/page.adoc)
lists every old name and its new one.
