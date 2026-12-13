/**
 * Copyright (C) 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.node.plugin.cache.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.gravitee.node.api.cache.ValueMapper;

/**
 * Stores values of one type as JSON. Fields the type does not know are ignored on read, so a node can read values written
 * by a newer version of the type. Its own writes, puts and computes alike, store only the fields its version knows: the
 * fields only a newer version has are lost from that entry.
 */
class JsonValueMapper<V> implements ValueMapper<V, String> {

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .registerModule(new Jdk8Module())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final Class<V> type;

    JsonValueMapper(Class<V> type) {
        this.type = type;
    }

    @Override
    public String toCachedValue(V value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot store a " + type.getName() + " as JSON", e);
        }
    }

    @Override
    public V toValue(String cachedValue) {
        try {
            return MAPPER.readValue(cachedValue, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read a " + type.getName() + " from JSON", e);
        }
    }
}
