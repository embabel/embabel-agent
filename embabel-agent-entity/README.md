# Embabel Agent Entity

The entity SPI: named entities, the relationships between them, and the
repository a provider implements to store and search them.

A named entity is a domain object, such as a person or a company, that has an
id, a name and a description, and can be linked to other entities.

It is a module of its own so that a provider of entities (the graph store in
[Dice](https://github.com/embabel/dice), or the in-memory one here) doesn't
have to pull in RAG, and so that RAG without a graph doesn't carry an entity
concept it doesn't use. An application has one provider: the repository bean
it defines (see "The SPI" below). It builds only on `embabel-agent-data` and
`embabel-agent-api`.

## Packages

| Package | Main types |
|---|---|
| `com.embabel.agent.entity.model` | `NamedEntity` (your domain type: an id, a name and a description), `NamedEntityData` and `SimpleNamedEntityData` (an entity's stored form: labels and a property map), `Relationship` (annotation for an edge), `RelationshipDirection`, `deriveRelationshipName`, `RelationshipNavigator` |
| `com.embabel.agent.entity.service` | `NamedEntityDataRepository` (the SPI), `RelationshipData` (an edge's name and properties), `NativeFinder` (an optional fast path to typed instances) |
| `com.embabel.agent.entity.service.support` | `InMemoryNamedEntityDataRepository`, `ChainedNativeFinder` |
| `com.embabel.agent.entity.filter` | `EntityPropertyFilter` (applies filters in memory to search results), `matchesEntityFilter` |

## The SPI

A provider implements `NamedEntityDataRepository`. It is the one authority that
saves, loads and searches a graph of named entities. It is built from the
search contracts in `embabel-agent-data` (`CoreSearchOperations`,
`FinderOperations`, `FilteringVectorSearch`, `FilteringTextSearch`) and from
`RelationshipNavigator`, which loads an edge when a `@Relationship` property is
read.

The platform registers no `NamedEntityDataRepository` bean. An application
defines one, as it does a Lucene store. Dice provides one backed by a graph store;
`InMemoryNamedEntityDataRepository` keeps entities in memory, for tests and
small applications.

## Where it sits

```
embabel-agent-rag-core ──> embabel-agent-entity ──> embabel-agent-data
                                   │                        ^
                                   └─> embabel-agent-api ───┘
```

- This module depends on `embabel-agent-data`, `embabel-agent-api` and `kotlin-reflect`.
- `embabel-agent-rag-core` depends on this module, so a RAG application gets it.
- This module never names a RAG class, and `embabel-agent-data` never names a
  class here. A test in rag-core (`MovedEntityClassesLoadTest`) checks the
  class files for both.

## Usage

Define entity types as interfaces, and declare their edges with `@Relationship`:

```kotlin
import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.entity.model.Relationship

interface Company : NamedEntity

interface Person : NamedEntity {

    @get:Relationship(name = "WORKS_FOR")
    val employer: Company?
}
```

Without a `name`, the edge is `HAS_` and the property name in upper snake case
(`HAS_EMPLOYER` here). The direction defaults to `OUTGOING`.

Provide the repository as a bean:

```kotlin
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.entity.service.NamedEntityDataRepository
import com.embabel.agent.entity.service.support.InMemoryNamedEntityDataRepository
import com.embabel.common.ai.model.DefaultModelSelectionCriteria
import com.embabel.common.ai.model.ModelProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class EntityConfig {

    @Bean
    fun namedEntityDataRepository(modelProvider: ModelProvider): NamedEntityDataRepository =
        InMemoryNamedEntityDataRepository(
            DataDictionary.fromClasses("people", Person::class.java, Company::class.java),
            // optional: without it, vector search returns nothing
            modelProvider.getEmbeddingService(DefaultModelSelectionCriteria),
        )
}
```

Save entities and an edge, then read the edge through the typed instance:

```kotlin
import com.embabel.agent.data.RetrievableIdentifier
import com.embabel.agent.entity.model.SimpleNamedEntityData
import com.embabel.agent.entity.service.RelationshipData

repository.save(
    SimpleNamedEntityData(
        id = "acme", name = "Acme", description = "A company",
        labels = setOf("Company"), properties = emptyMap(),
    )
)
repository.save(
    SimpleNamedEntityData(
        id = "alice", name = "Alice", description = "An engineer",
        labels = setOf("Person"), properties = emptyMap(),
    )
)
repository.mergeRelationship(
    RetrievableIdentifier("alice", "Person"),
    RetrievableIdentifier("acme", "Company"),
    RelationshipData("WORKS_FOR"),
)

val alice = repository.findTypedById("alice", Person::class.java)
println(alice?.employer?.name) // Acme
```

The [RAG reference](../embabel-agent-docs/src/main/asciidoc/reference/rag/page.adoc)
("Named Entities") shows the bean in Java too.

## Coming from 1.5.x

These types used to live in `com.embabel.agent.rag`, and
`com.embabel.agent.rag.filter.InMemoryPropertyFilter` is now `EntityPropertyFilter`.
The "Migrating from 1.5.x" note under "Named Entities" in the
[RAG reference](../embabel-agent-docs/src/main/asciidoc/reference/rag/page.adoc)
lists every old name and its new one.
