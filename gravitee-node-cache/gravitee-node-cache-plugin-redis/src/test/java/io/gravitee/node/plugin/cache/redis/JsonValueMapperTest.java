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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class JsonValueMapperTest {

    public record Item(String name, Instant at, Duration lifetime, List<String> tags, Map<String, Integer> counts, Optional<String> note) {}

    public enum Status {
        PENDING,
        APPROVED,
    }

    public record Wrapper(Status status, Item item) {}

    public static class Unserializable {

        public String getBroken() {
            throw new IllegalStateException("cannot read");
        }
    }

    private final JsonValueMapper<Item> mapper = new JsonValueMapper<>(Item.class);

    @Test
    void should_read_back_the_value_it_stored() {
        Item item = new Item(
            "x",
            Instant.parse("2026-10-20T20:23:24.057819Z"),
            Duration.ofHours(1),
            List.of("a", "b"),
            Map.of("n", 1),
            Optional.of("note")
        );
        assertThat(mapper.toValue(mapper.toCachedValue(item))).isEqualTo(item);
    }

    @Test
    void should_read_back_absent_and_null_fields() {
        Item item = new Item("x", null, null, null, null, Optional.empty());
        assertThat(mapper.toValue(mapper.toCachedValue(item))).isEqualTo(item);
    }

    @Test
    void should_read_back_nested_values_and_enums() {
        JsonValueMapper<Wrapper> wrapperMapper = new JsonValueMapper<>(Wrapper.class);
        Wrapper wrapper = new Wrapper(Status.APPROVED, new Item("x", Instant.EPOCH, null, List.of(), Map.of(), Optional.empty()));
        assertThat(wrapperMapper.toValue(wrapperMapper.toCachedValue(wrapper))).isEqualTo(wrapper);
    }

    @Test
    void should_store_dates_as_iso_text() {
        String json = mapper.toCachedValue(new Item("x", Instant.parse("2026-10-20T20:23:24Z"), null, null, null, Optional.empty()));
        assertThat(json).contains("\"at\":\"2026-10-20T20:23:24Z\"");
    }

    @Test
    void should_ignore_fields_the_type_does_not_know() {
        assertThat(mapper.toValue("{\"name\":\"x\",\"addedByANewerNode\":true}").name()).isEqualTo("x");
    }

    @Test
    void should_store_simple_types() {
        JsonValueMapper<String> strings = new JsonValueMapper<>(String.class);
        JsonValueMapper<Long> longs = new JsonValueMapper<>(Long.class);
        assertThat(strings.toValue(strings.toCachedValue("text"))).isEqualTo("text");
        assertThat(longs.toValue(longs.toCachedValue(42L))).isEqualTo(42L);
    }

    @Test
    void should_fail_with_the_type_name_when_the_value_cannot_be_stored() {
        JsonValueMapper<Unserializable> unserializable = new JsonValueMapper<>(Unserializable.class);
        assertThatThrownBy(() -> unserializable.toCachedValue(new Unserializable()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(Unserializable.class.getName())
            .hasCauseInstanceOf(JsonProcessingException.class);
    }

    @Test
    void should_fail_with_the_type_name_when_the_stored_value_cannot_be_read() {
        assertThatThrownBy(() -> mapper.toValue("not json"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(Item.class.getName())
            .hasCauseInstanceOf(JsonProcessingException.class);
    }
}
