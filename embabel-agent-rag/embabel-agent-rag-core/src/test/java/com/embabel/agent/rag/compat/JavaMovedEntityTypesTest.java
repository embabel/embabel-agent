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
package com.embabel.agent.rag.compat;

import com.embabel.agent.core.DataDictionary;
import com.embabel.agent.data.Datum;
import com.embabel.agent.data.Retrievable;
import com.embabel.agent.data.RetrievableIdentifier;
import com.embabel.agent.data.embedding.Embeddable;
import com.embabel.agent.data.embedding.Embedded;
import com.embabel.agent.data.filter.LabelFilter;
import com.embabel.agent.data.search.CoreSearchOperations;
import com.embabel.agent.data.search.FilteringTextSearch;
import com.embabel.agent.data.search.FilteringVectorSearch;
import com.embabel.agent.data.search.FinderOperations;
import com.embabel.agent.data.search.SearchOperations;
import com.embabel.agent.data.search.TextQueryMode;
import com.embabel.agent.data.search.TextSearch;
import com.embabel.agent.data.search.TypeRetrievalOperations;
import com.embabel.agent.data.search.VectorSearch;
import com.embabel.agent.entity.filter.EntityPropertyFilter;
import com.embabel.agent.entity.filter.MatchesEntityFilterKt;
import com.embabel.agent.entity.model.NamedEntity;
import com.embabel.agent.entity.model.NamedEntityData;
import com.embabel.agent.entity.model.Relationship;
import com.embabel.agent.entity.model.RelationshipDirection;
import com.embabel.agent.entity.model.RelationshipKt;
import com.embabel.agent.entity.model.RelationshipNavigator;
import com.embabel.agent.entity.model.SimpleNamedEntityData;
import com.embabel.agent.entity.service.NamedEntityDataRepository;
import com.embabel.agent.entity.service.NativeFinder;
import com.embabel.agent.entity.service.RelationshipData;
import com.embabel.agent.entity.service.support.ChainedNativeFinder;
import com.embabel.agent.entity.service.support.InMemoryNamedEntityDataRepository;
import com.embabel.agent.rag.model.Chunk;
import com.embabel.agent.rag.model.ContentElement;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Java code reaches the fundamental types by their com.embabel.agent.data names in
 * embabel-agent-data, and the entity types by their com.embabel.agent.entity names. This file
 * compiles only if every one of them is there.
 */
class JavaMovedEntityTypesTest {

    public interface JCompany extends NamedEntity {
    }

    public interface JEmployee extends NamedEntity {

        @Relationship(name = "WORKS_AT", direction = RelationshipDirection.OUTGOING)
        JCompany getEmployer();
    }

    /**
     * A Java subclass of the in-memory repository, as applications write them.
     */
    static class CountingRepository extends InMemoryNamedEntityDataRepository {

        int saves;

        CountingRepository(DataDictionary dataDictionary) {
            super(dataDictionary);
        }

        @Override
        public NamedEntityData save(NamedEntityData entity) {
            saves++;
            return super.save(entity);
        }
    }

    private final DataDictionary dictionary = DataDictionary.fromClasses("compat", JEmployee.class, JCompany.class);

    private static NamedEntityData entity(String id, String name, String label) {
        return new SimpleNamedEntityData(id, null, name, name, Set.of(label), Map.of(), Map.of(), null);
    }

    @Test
    void theRepositoryIsEverySearchContract() {
        var repository = new InMemoryNamedEntityDataRepository(dictionary);
        List<Object> contracts = List.of(
                (SearchOperations) repository,
                (TypeRetrievalOperations) repository,
                (FinderOperations) repository,
                (VectorSearch) repository,
                (FilteringVectorSearch) repository,
                (TextSearch) repository,
                (FilteringTextSearch) repository,
                (CoreSearchOperations) repository,
                (RelationshipNavigator) repository,
                (NamedEntityDataRepository) repository
        );
        contracts.forEach(contract -> assertSame(repository, contract));
        assertNotNull(TextQueryMode.valueOf("LITERAL"));
    }

    @Test
    void relationshipNavigationWorksFromAJavaSubclass() {
        var repository = new CountingRepository(dictionary);
        repository.save(entity("e1", "Ada", "JEmployee"));
        repository.save(entity("c1", "Acme", "JCompany"));
        repository.createRelationship(
                new RetrievableIdentifier("e1", "JEmployee"),
                new RetrievableIdentifier("c1", "JCompany"),
                new RelationshipData("WORKS_AT", Map.of())
        );

        JEmployee employee = repository.findById("e1", JEmployee.class);

        assertEquals(2, repository.saves);
        assertEquals("Acme", employee.getEmployer().getName());
    }

    @Test
    void filtersTopLevelFunctionsAndConstantsResolve() {
        var data = entity("e1", "Ada", "JEmployee");
        LabelFilter filter = new LabelFilter.HasAnyLabel("JEmployee");

        assertTrue(MatchesEntityFilterKt.matchesEntityFilter(data, filter));
        assertTrue(EntityPropertyFilter.INSTANCE.matchesEntity(filter, data));
        assertTrue(data.labels().contains(NamedEntityData.ENTITY_LABEL));
        assertEquals("HAS_EMPLOYER", RelationshipKt.deriveRelationshipName("getEmployer"));
        assertNotNull(new ChainedNativeFinder(NativeFinder.NONE));
    }

    @Test
    void ragCoreContentTypesStillExtendTheFundamentalTypes() {
        Chunk chunk = Chunk.create("text", "parent");
        Datum datum = chunk;
        Retrievable retrievable = chunk;
        Embeddable embeddable = chunk;
        ContentElement element = chunk;

        assertSame(datum, retrievable);
        assertSame(embeddable, element);
        assertNotNull(Embedded.class);
        assertEquals(new RetrievableIdentifier("c1", "Chunk"), Chunk.identifier("c1"));
    }
}
