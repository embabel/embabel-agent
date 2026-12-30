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
package com.embabel.agent.entity.filter;

import com.embabel.agent.data.filter.LabelFilter;
import com.embabel.agent.data.filter.PropertyFilter;
import com.embabel.agent.entity.model.NamedEntityData;
import com.embabel.agent.entity.model.SimpleNamedEntityData;
import com.embabel.common.core.types.SimilarityResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Calls {@link EntityPropertyFilter} as a static utility, the way the RAG reference's Java example does.
 */
class JavaEntityPropertyFilterTest {

    private static NamedEntityData entity(String id, String label, String owner) {
        return new SimpleNamedEntityData(id, null, id, "", Set.of(label), Map.of(), Map.of("ownerId", owner), null);
    }

    @Test
    void filterResultsIsStaticWithEntitiesOnlyDefaulted() {
        NamedEntityData ada = entity("p1", "Person", "alice");
        NamedEntityData acme = entity("o1", "Organization", "alice");
        NamedEntityData bob = entity("p2", "Person", "bob");
        List<SimilarityResult<NamedEntityData>> results = List.of(
                SimilarityResult.create(ada, 0.9),
                SimilarityResult.create(acme, 0.8),
                SimilarityResult.create(bob, 0.7));
        PropertyFilter metadataFilter = PropertyFilter.eq("ownerId", "alice");
        LabelFilter labelFilter = LabelFilter.hasAnyLabel("Person");

        List<SimilarityResult<NamedEntityData>> filtered =
                EntityPropertyFilter.filterResults(results, metadataFilter, labelFilter);

        assertEquals(List.of(ada), filtered.stream().map(SimilarityResult::getMatch).toList());
        assertEquals(filtered, EntityPropertyFilter.filterResults(results, metadataFilter, labelFilter, true));
        assertTrue(EntityPropertyFilter.matchesEntity(labelFilter, bob));
    }
}
