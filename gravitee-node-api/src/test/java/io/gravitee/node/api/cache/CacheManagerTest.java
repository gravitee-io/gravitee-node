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
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Test;

/**
 * Cache managers that keep values in memory ignore the value type: by default, a typed cache is the cache of that name and
 * configuration.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class CacheManagerTest {

    @Test
    @SuppressWarnings("unchecked")
    void should_create_a_typed_cache_as_an_untyped_one() {
        CacheManager cacheManager = mock(CacheManager.class, CALLS_REAL_METHODS);
        CacheConfiguration configuration = CacheConfiguration.builder().timeToLiveInMs(1_000).build();
        Cache<String, Integer> cache = mock(Cache.class);
        doReturn(cache).when(cacheManager).getOrCreateCache("cache", configuration);

        Cache<String, Integer> typed = cacheManager.getOrCreateCache("cache", configuration, Integer.class);

        assertThat(typed).isSameAs(cache);
        verify(cacheManager).getOrCreateCache("cache", configuration);
    }
}
