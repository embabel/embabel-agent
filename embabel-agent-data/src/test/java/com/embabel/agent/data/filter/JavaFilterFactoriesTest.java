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
package com.embabel.agent.data.filter;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Calls the filter factories as static methods, the way the RAG reference's Java examples do,
 * so those examples keep compiling.
 */
class JavaFilterFactoriesTest {

    @Test
    void labelFilterFactoriesAreStatic() {
        LabelFilter personFilter = LabelFilter.hasAnyLabel("Person");
        LabelFilter labelFilter = LabelFilter.hasAnyLabel("Person", "Organization");

        assertEquals(new LabelFilter.HasAnyLabel(Set.of("Person")), personFilter);
        assertEquals(new LabelFilter.HasAnyLabel(Set.of("Person", "Organization")), labelFilter);
        assertEquals(labelFilter, LabelFilter.hasAnyLabel(Set.of("Person", "Organization")));
        assertEquals(labelFilter, LabelFilter.hasAnyLabel(List.of("Person", "Organization")));
    }

    @Test
    void labelFilterCombinesWithStaticPropertyFilters() {
        PropertyFilter complexFilter = LabelFilter.hasAnyLabel("Person")
                .and(PropertyFilter.eq("status", "active"))
                .and(PropertyFilter.gte("score", 0.8));
        PropertyFilter orFilter = LabelFilter.hasAnyLabel("Person")
                .or(PropertyFilter.eq("fallback", true));
        PropertyFilter notDeleted = LabelFilter.hasAnyLabel("Person")
                .and(PropertyFilter.not(PropertyFilter.eq("status", "deleted")));

        assertEquals(
                new PropertyFilter.And(List.of(
                        new PropertyFilter.And(List.of(
                                new LabelFilter.HasAnyLabel("Person"),
                                new PropertyFilter.Eq("status", "active"))),
                        new PropertyFilter.Gte("score", 0.8))),
                complexFilter);
        assertEquals(
                new PropertyFilter.Or(List.of(
                        new LabelFilter.HasAnyLabel("Person"),
                        new PropertyFilter.Eq("fallback", true))),
                orFilter);
        assertEquals(
                new PropertyFilter.And(List.of(
                        new LabelFilter.HasAnyLabel("Person"),
                        new PropertyFilter.Not(new PropertyFilter.Eq("status", "deleted")))),
                notDeleted);
    }

    @Test
    void propertyFilterFactoriesAreStatic() {
        PropertyFilter accessFilter = PropertyFilter.or(
                PropertyFilter.and(
                        PropertyFilter.eq("owner", "alice"),
                        PropertyFilter.ne("status", "deleted")
                ),
                PropertyFilter.eq("role", "admin")
        );
        PropertyFilter departments = PropertyFilter.in("departmentId", List.of("d1", "d2"));

        assertEquals(new PropertyFilter.In("departmentId", List.of("d1", "d2")), departments);
        assertEquals(departments, PropertyFilter.in("departmentId", "d1", "d2"));
        assertEquals(new PropertyFilter.Nin("status", List.of("deleted", "archived")),
                PropertyFilter.nin("status", "deleted", "archived"));
        assertEquals(new PropertyFilter.Lt("priority", 5), PropertyFilter.lt("priority", 5));
        assertTrue(InMemoryPropertyFilter.INSTANCE.matches(accessFilter, Map.of("role", "admin")));
        assertFalse(InMemoryPropertyFilter.INSTANCE.matches(accessFilter, Map.of("owner", "alice", "status", "deleted")));
    }
}
