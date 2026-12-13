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
package io.gravitee.node.api.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

/**
 * The compute methods taking a time to live default to the ones without, so caches that do not support a per-entry time to
 * live keep working unchanged.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CacheTest {

    private final Function<String, String> mapping = key -> "computed";
    private final BiFunction<String, String, String> remapping = (key, value) -> "computed";
    private Cache<String, String> cache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void beforeEach() {
        cache = mock(Cache.class, CALLS_REAL_METHODS);
        doReturn("computed").when(cache).computeIfAbsent(eq("key"), any(Function.class));
        doReturn("computed").when(cache).computeIfPresent(eq("key"), any(BiFunction.class));
        doReturn("computed").when(cache).compute(eq("key"), any(BiFunction.class));
    }

    @Test
    void should_compute_if_absent_ignoring_the_ttl() {
        assertThat(cache.computeIfAbsent("key", mapping, 1, TimeUnit.SECONDS)).isEqualTo("computed");
        verify(cache).computeIfAbsent("key", mapping);
    }

    @Test
    void should_compute_if_present_ignoring_the_ttl() {
        assertThat(cache.computeIfPresent("key", remapping, 1, TimeUnit.SECONDS)).isEqualTo("computed");
        verify(cache).computeIfPresent("key", remapping);
    }

    @Test
    void should_compute_ignoring_the_ttl() {
        assertThat(cache.compute("key", remapping, 1, TimeUnit.SECONDS)).isEqualTo("computed");
        verify(cache).compute("key", remapping);
    }

    @Test
    void should_rx_compute_if_absent_through_the_blocking_compute_with_ttl() {
        cache.rxComputeIfAbsent("key", mapping, 1, TimeUnit.SECONDS).test().awaitDone(5, TimeUnit.SECONDS).assertValue("computed");
        verify(cache).computeIfAbsent("key", mapping, 1, TimeUnit.SECONDS);
    }

    @Test
    void should_rx_compute_if_present_through_the_blocking_compute_with_ttl() {
        cache.rxComputeIfPresent("key", remapping, 1, TimeUnit.SECONDS).test().awaitDone(5, TimeUnit.SECONDS).assertValue("computed");
        verify(cache).computeIfPresent("key", remapping, 1, TimeUnit.SECONDS);
    }

    @Test
    void should_rx_compute_through_the_blocking_compute_with_ttl() {
        cache.rxCompute("key", remapping, 1, TimeUnit.SECONDS).test().awaitDone(5, TimeUnit.SECONDS).assertValue("computed");
        verify(cache).compute("key", remapping, 1, TimeUnit.SECONDS);
    }

    @Test
    void should_complete_empty_when_the_computed_value_is_null() {
        doReturn(null).when(cache).compute(eq("key"), any(BiFunction.class));
        cache.rxCompute("key", remapping, 1, TimeUnit.SECONDS).test().awaitDone(5, TimeUnit.SECONDS).assertComplete().assertNoValues();
    }
}
