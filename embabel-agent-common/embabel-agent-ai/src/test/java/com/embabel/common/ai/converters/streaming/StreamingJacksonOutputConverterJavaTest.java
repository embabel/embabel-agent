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
package com.embabel.common.ai.converters.streaming;

import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class StreamingJacksonOutputConverterJavaTest {

    record Dog(String name, int age) {
    }

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    // Java sees the constructors with all parameters; the Kotlin default arguments are not visible from Java.
    @Test
    void constructorWithCustomizerAcceptsJavaLambda() {
        var converter = new StreamingJacksonOutputConverter<>(Dog.class, objectMapper, field -> true, false,
                builder -> builder.forFields().withDescriptionResolver(field -> "customized"));

        var schema = objectMapper.readTree(converter.getJsonSchema());

        assertThat(schema.at("/properties/name/description").asText()).isEqualTo("customized");
    }

    @Test
    void typeReferenceConstructorWithCustomizerAcceptsJavaLambda() {
        var converter = new StreamingJacksonOutputConverter<>(new ParameterizedTypeReference<Dog>() {
        }, objectMapper, field -> true, false,
                builder -> builder.forFields().withDescriptionResolver(field -> "customized"));

        var schema = objectMapper.readTree(converter.getJsonSchema());

        assertThat(schema.at("/properties/name/description").asText()).isEqualTo("customized");
    }

    @Test
    void constructorWithoutCustomizerLeavesSchemaAsItIs() {
        var converter = new StreamingJacksonOutputConverter<>(Dog.class, objectMapper, field -> true, true);

        var schema = objectMapper.readTree(converter.getJsonSchema());

        assertThat(schema.at("/properties/name/description").isMissingNode()).isTrue();
    }
}
