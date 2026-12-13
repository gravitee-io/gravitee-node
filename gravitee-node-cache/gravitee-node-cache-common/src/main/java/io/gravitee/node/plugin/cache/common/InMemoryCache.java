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
package io.gravitee.node.plugin.cache.common;

import com.github.benmanes.caffeine.cache.Caffeine;
import io.gravitee.node.api.cache.Cache;
import io.gravitee.node.api.cache.CacheConfiguration;
import io.gravitee.node.api.cache.CacheListener;
import java.util.AbstractMap;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;

/**
 * @author Guillaume LAMIRAND (guillaume.lamirand at graviteesource.com)
 * @author GraviteeSource Team
 */
@CustomLog
public class InMemoryCache<K, V> implements Cache<K, V> {

    private final String name;
    private final CacheConfiguration configuration;
    private final com.github.benmanes.caffeine.cache.Cache<K, ExpiringValue<V>> internalCache;
    private final Map<String, CacheListener<K, V>> cacheListeners = new HashMap<>();
    private static final ExecutorService executorService = Executors.newSingleThreadExecutor(r ->
        new Thread(r, "gio-cache-in-memory-listeners")
    );

    /** The time, in milliseconds, against which an entry's own time to live is checked. */
    private final LongSupplier clock;

    public InMemoryCache(final String name, final CacheConfiguration configuration) {
        this(name, configuration, System::currentTimeMillis);
    }

    InMemoryCache(final String name, final CacheConfiguration configuration, final LongSupplier clock) {
        this.name = name;
        this.configuration = configuration;
        this.clock = clock;

        Caffeine<Object, Object> cacheBuilder = Caffeine.newBuilder();
        cacheBuilder.executor(executorService);
        if (configuration.getMaxSize() > 0) {
            cacheBuilder.maximumSize(configuration.getMaxSize());
        }
        if (configuration.getTimeToIdleInMs() > 0) {
            cacheBuilder.expireAfterAccess(configuration.getTimeToIdleInMs(), TimeUnit.MILLISECONDS);
        }
        if (configuration.getTimeToLiveInMs() > 0) {
            cacheBuilder.expireAfterWrite(configuration.getTimeToLiveInMs(), TimeUnit.MILLISECONDS);
        }
        cacheBuilder.removalListener((k, v, cause) ->
            cacheListeners.forEach((id, listener) -> {
                try {
                    K typeKey = (K) k;
                    ExpiringValue<V> expiringValue = (ExpiringValue<V>) v;
                    V value = expiringValue != null ? expiringValue.value : null;
                    switch (cause) {
                        case EXPLICIT:
                            if (expiringValue != null && expiringValue.hasExpired()) {
                                listener.onEntryExpired(typeKey, value);
                            } else {
                                listener.onEntryEvicted(typeKey, value);
                            }
                            break;
                        case EXPIRED:
                            listener.onEntryExpired(typeKey, value);
                            break;
                        case SIZE:
                            listener.onEntryEvicted(typeKey, value);
                            break;
                        case REPLACED:
                            // A write over an entry past its own time to live replaces it before any read removed it
                            if (expiringValue != null && expiringValue.hasExpired()) {
                                listener.onEntryExpired(typeKey, value);
                            }
                            break;
                        case COLLECTED:
                        default:
                            break;
                    }
                } catch (Exception e) {
                    log.error("Unable to trigger cache listener");
                }
            })
        );
        internalCache = cacheBuilder.build();
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public int size() {
        return (int) internalCache.estimatedSize();
    }

    @Override
    public boolean isEmpty() {
        return this.size() == 0;
    }

    @Override
    public Collection<V> values() {
        return this.internalCache.asMap()
            .entrySet()
            .stream()
            .map(entry -> {
                K key = entry.getKey();
                ExpiringValue<V> expiringValue = entry.getValue();
                if (expiringValue.hasExpired()) {
                    internalCache.invalidate(key);
                    return null;
                }
                return expiringValue.value;
            })
            .filter(Objects::nonNull)
            .toList();
    }

    @Override
    public Set<K> keys() {
        return this.internalCache.asMap().keySet();
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        return this.internalCache.asMap()
            .entrySet()
            .stream()
            .map(entry -> {
                K key = entry.getKey();
                ExpiringValue<V> expiringValue = entry.getValue();
                if (expiringValue.hasExpired()) {
                    internalCache.invalidate(key);
                    return null;
                }
                return new AbstractMap.SimpleEntry<>(key, expiringValue.value);
            })
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    }

    @Override
    public boolean containsKey(final K key) {
        return get(key) != null;
    }

    @Override
    public V get(final K key) {
        ExpiringValue<V> expiringValue = internalCache.getIfPresent(key);
        // If value is present and expired invalidates cache and return null, otherwise return value
        if (expiringValue != null) {
            if (expiringValue.hasExpired()) {
                internalCache.invalidate(key);
                return null;
            }
            return expiringValue.value;
        }
        return null;
    }

    @Override
    public V put(K key, V value) {
        return this.put(key, value, 0, TimeUnit.MILLISECONDS);
    }

    @Override
    public V put(K key, V value, long ttl, TimeUnit ttlUnit) {
        long ttlMillis = computeTTLMillis(ttl, ttlUnit);

        // Replacing through the map returns the previous entry atomically: concurrent puts each get a distinct previous value.
        ExpiringValue<V> previous = this.internalCache.asMap().put(key, new ExpiringValue<>(value, computeExpirationTimeMillis(ttlMillis)));
        V oldValue = previous == null || previous.hasExpired() ? null : previous.value;

        notifyListeners(key, value, oldValue);

        return oldValue;
    }

    @Override
    public void putAll(final Map<? extends K, ? extends V> values) {
        Map<K, V> oldValues = new HashMap<>();
        if (!cacheListeners.isEmpty()) {
            values
                .keySet()
                .forEach(key -> {
                    V oldValue = this.get(key);
                    if (oldValue != null) {
                        oldValues.put(key, oldValue);
                    }
                });
        }
        Map<K, ExpiringValue<V>> expiringValueMap = values
            .entrySet()
            .stream()
            .collect(Collectors.toMap(Map.Entry::getKey, e -> new ExpiringValue<>(e.getValue(), 0)));

        this.internalCache.putAll(expiringValueMap);

        executorService.execute(() ->
            cacheListeners.forEach((id, listener) ->
                values.forEach((key, value) -> {
                    if (!oldValues.containsKey(key)) {
                        listener.onEntryAdded(key, value);
                    } else {
                        listener.onEntryUpdated(key, oldValues.get(key), value);
                    }
                })
            )
        );
    }

    @Override
    public V computeIfAbsent(final K key, final Function<? super K, ? extends V> remappingFunction) {
        return this.computeIfAbsent(key, remappingFunction, 0, TimeUnit.MILLISECONDS);
    }

    @Override
    public V computeIfAbsent(final K key, final Function<? super K, ? extends V> mappingFunction, final long ttl, final TimeUnit ttlUnit) {
        long ttlMillis = computeTTLMillis(ttl, ttlUnit);
        while (true) {
            // An entry past its own time to live is absent: removed first, so that the mapping function runs.
            removeIfExpired(key);
            boolean[] computed = { false };
            ExpiringValue<V> result = this.internalCache.asMap().computeIfAbsent(key, k -> {
                computed[0] = true;
                V applied = mappingFunction.apply(k);
                notifyListeners(k, applied, null);
                return buildExpiringValue(applied, ttlMillis);
            });
            if (result == null || computed[0] || !result.hasExpired()) {
                // A value computed here is returned even when its time to live has already passed, so a function slower
                // than the time to live runs once.
                return result == null ? null : result.value;
            }
            // The entry found reached its own time to live after the check above: remove it and compute again.
        }
    }

    @Override
    public V computeIfPresent(final K key, final BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        return this.computeIfPresent(key, remappingFunction, 0, TimeUnit.MILLISECONDS);
    }

    @Override
    public V computeIfPresent(
        final K key,
        final BiFunction<? super K, ? super V, ? extends V> remappingFunction,
        final long ttl,
        final TimeUnit ttlUnit
    ) {
        long ttlMillis = computeTTLMillis(ttl, ttlUnit);
        removeIfExpired(key);
        ExpiringValue<V> result = this.internalCache.asMap().computeIfPresent(key, (k, v) -> {
            if (v.hasExpired()) {
                return null;
            }
            V applied = remappingFunction.apply(k, v.value);
            notifyListeners(k, applied, v.value);
            return buildExpiringValue(applied, ttlMillis);
        });
        return result == null ? null : result.value;
    }

    @Override
    public V compute(final K key, final BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        return this.compute(key, remappingFunction, 0, TimeUnit.MILLISECONDS);
    }

    @Override
    public V compute(
        final K key,
        final BiFunction<? super K, ? super V, ? extends V> remappingFunction,
        final long ttl,
        final TimeUnit ttlUnit
    ) {
        long ttlMillis = computeTTLMillis(ttl, ttlUnit);
        removeIfExpired(key);
        ExpiringValue<V> result = this.internalCache.asMap().compute(key, (k, v) -> {
            V old = v == null || v.hasExpired() ? null : v.value;
            V applied = remappingFunction.apply(k, old);
            notifyListeners(k, applied, old);
            return buildExpiringValue(applied, ttlMillis);
        });
        return result == null ? null : result.value;
    }

    @Override
    public V evict(final K key) {
        V currentValue = this.get(key);
        this.internalCache.invalidate(key);
        return currentValue;
    }

    @Override
    public void clear() {
        this.internalCache.invalidateAll();
    }

    @Override
    public String addCacheListener(final CacheListener<K, V> cacheListener) {
        String listenerCacheId = io.gravitee.common.utils.UUID.random().toString();
        cacheListeners.put(listenerCacheId, cacheListener);

        return listenerCacheId;
    }

    @Override
    public boolean removeCacheListener(final String listenerCacheId) {
        return cacheListeners.remove(listenerCacheId) != null;
    }

    private long computeTTLMillis(final long ttl, final TimeUnit ttlUnit) {
        long ttlMillis = TimeUnit.MILLISECONDS.convert(ttl, ttlUnit);
        if (this.configuration.getTimeToLiveInMs() > 0 && this.configuration.getTimeToLiveInMs() < ttlMillis) {
            throw new IllegalArgumentException("TTL can't be bigger than ttl defined in the cache configuration");
        }
        return ttlMillis;
    }

    /**
     * Removes the entry when it is past its own time to live, which the cache only checks when the entry is read. The removal
     * is reported to the listeners as an expiry, as on get.
     */
    private void removeIfExpired(final K key) {
        ExpiringValue<V> current = this.internalCache.asMap().get(key);
        if (current != null && current.hasExpired()) {
            this.internalCache.asMap().remove(key, current);
        }
    }

    private long computeExpirationTimeMillis(final long ttlMillis) {
        return ttlMillis > 0 ? clock.getAsLong() + ttlMillis : 0;
    }

    private void notifyListeners(final K key, final V value, final V oldValue) {
        executorService.execute(() ->
            cacheListeners.forEach((id, listener) -> {
                if (value == null) {
                    // A compute returning null removes the entry, which the removal listener reports, or writes nothing.
                    return;
                }
                if (oldValue == null) {
                    listener.onEntryAdded(key, value);
                } else {
                    listener.onEntryUpdated(key, oldValue, value);
                }
            })
        );
    }

    @RequiredArgsConstructor
    private class ExpiringValue<T> {

        private final T value;

        private final long expirationTimeMillis;

        public boolean hasExpired() {
            return expirationTimeMillis > 0 && expirationTimeMillis <= clock.getAsLong();
        }
    }

    private ExpiringValue<V> buildExpiringValue(V applied, long ttlMillis) {
        return applied == null ? null : new ExpiringValue<>(applied, computeExpirationTimeMillis(ttlMillis));
    }
}
