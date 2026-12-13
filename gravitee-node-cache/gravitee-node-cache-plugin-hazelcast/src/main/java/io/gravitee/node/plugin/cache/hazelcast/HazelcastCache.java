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
package io.gravitee.node.plugin.cache.hazelcast;

import com.hazelcast.core.EntryEvent;
import com.hazelcast.map.IMap;
import com.hazelcast.map.impl.MapListenerAdapter;
import io.gravitee.node.api.cache.Cache;
import io.gravitee.node.api.cache.CacheListener;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;

/**
 * @author David BRASSELY (david.brassely at graviteesource.com)
 * @author GraviteeSource Team
 */
@RequiredArgsConstructor
public class HazelcastCache<K, V> implements Cache<K, V> {

    private final IMap<K, V> cache;
    private final long timeToLiveInMs;

    @Override
    public String getName() {
        return cache.getName();
    }

    @Override
    public int size() {
        return this.cache.size();
    }

    @Override
    public boolean isEmpty() {
        return this.cache.isEmpty();
    }

    @Override
    public Collection<V> values() {
        return this.cache.values();
    }

    @Override
    public Set<K> keys() {
        return this.cache.keySet();
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        return this.cache.entrySet();
    }

    @Override
    public boolean containsKey(final K key) {
        return this.cache.containsKey(key);
    }

    @Override
    public V get(K key) {
        return this.cache.get(key);
    }

    @Override
    public Maybe<V> rxGet(final K key) {
        return Maybe.defer(() -> Maybe.fromCompletionStage(this.cache.getAsync(key)));
    }

    @Override
    public V put(K key, V value) {
        if (timeToLiveInMs > 0) {
            return this.cache.put(key, value, toSecondsRoundingUp(timeToLiveInMs), TimeUnit.SECONDS);
        } else {
            return this.cache.put(key, value);
        }
    }

    @Override
    public Maybe<V> rxPut(final K key, final V value) {
        return Maybe.defer(() -> Maybe.fromCompletionStage(this.cache.putAsync(key, value)));
    }

    @Override
    public V put(K key, V value, long ttl, TimeUnit ttlUnit) {
        long ttlInMs = checkTimeToLive(ttl, ttlUnit);
        if (ttlInMs > 0) {
            return this.cache.put(key, value, toSecondsRoundingUp(ttlInMs), TimeUnit.SECONDS);
        }
        // No ttl of its own: the cache's applies. IMap.put with a ttl of 0 would mean "never expires" and ignore it.
        return put(key, value);
    }

    /**
     * Hazelcast expires entries with a one-second resolution: a duration under one second makes the entry expire at once,
     * and 0 means it never expires. Round up so that an entry is never dropped before its time.
     */
    static long toSecondsRoundingUp(long durationInMs) {
        return (durationInMs + 999) / 1000;
    }

    /**
     * Writes the entries one by one: unlike {@code IMap.putAll}, a single write waits for the lock a compute with a time to live
     * holds on its key, so it is not lost under the compute's result.
     */
    @Override
    public void putAll(Map<? extends K, ? extends V> m) {
        m.forEach(this.cache::set);
    }

    @Override
    public Completable rxPutAll(final Map<? extends K, ? extends V> m) {
        return Flowable.fromIterable(m.entrySet()).flatMapCompletable(entry ->
            Completable.defer(() -> Completable.fromCompletionStage(this.cache.setAsync(entry.getKey(), entry.getValue())))
        );
    }

    @Override
    public V computeIfAbsent(final K key, final Function<? super K, ? extends V> remappingFunction) {
        return this.cache.computeIfAbsent(key, remappingFunction);
    }

    @Override
    public V computeIfPresent(final K key, final BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        return this.cache.computeIfPresent(key, remappingFunction);
    }

    @Override
    public V compute(final K key, final BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        return this.cache.compute(key, remappingFunction);
    }

    /**
     * Same as {@link #computeIfAbsent(Object, Function)}, the written entry expiring after the given time to live.
     * The key is locked for the duration of the call, which makes four blocking calls to the member owning the key (lock,
     * get, write, unlock): concurrent writers of the key wait for one another.
     */
    @Override
    public V computeIfAbsent(final K key, final Function<? super K, ? extends V> mappingFunction, final long ttl, final TimeUnit ttlUnit) {
        return computeLocked(key, (k, current) -> mappingFunction.apply(k), true, false, ttl, ttlUnit);
    }

    /**
     * Same as {@link #computeIfPresent(Object, BiFunction)}, the written entry expiring after the given time to live.
     * The key is locked for the duration of the call, which makes four blocking calls to the member owning the key (lock,
     * get, write, unlock): concurrent writers of the key wait for one another.
     */
    @Override
    public V computeIfPresent(
        final K key,
        final BiFunction<? super K, ? super V, ? extends V> remappingFunction,
        final long ttl,
        final TimeUnit ttlUnit
    ) {
        return computeLocked(key, remappingFunction, false, true, ttl, ttlUnit);
    }

    /**
     * Same as {@link #compute(Object, BiFunction)}, the written entry expiring after the given time to live.
     * The key is locked for the duration of the call, which makes four blocking calls to the member owning the key (lock,
     * get, write, unlock): concurrent writers of the key wait for one another.
     */
    @Override
    public V compute(
        final K key,
        final BiFunction<? super K, ? super V, ? extends V> remappingFunction,
        final long ttl,
        final TimeUnit ttlUnit
    ) {
        return computeLocked(key, remappingFunction, true, true, ttl, ttlUnit);
    }

    private V computeLocked(
        final K key,
        final BiFunction<? super K, ? super V, ? extends V> remappingFunction,
        final boolean computeWhenAbsent,
        final boolean computeWhenPresent,
        final long ttl,
        final TimeUnit ttlUnit
    ) {
        long ttlInMs = checkTimeToLive(ttl, ttlUnit);
        // IMap has no compare-and-set that also sets a time to live. Holding the key lock makes the read, the function and the
        // write atomic, as Hazelcast holds back the writes of other callers on a locked key.
        this.cache.lock(key);
        try {
            V current = this.cache.get(key);
            if (current == null ? !computeWhenAbsent : !computeWhenPresent) {
                return current;
            }
            V computed = remappingFunction.apply(key, current);
            if (computed == null) {
                if (current != null) {
                    this.cache.delete(key);
                }
            } else if (ttlInMs > 0) {
                this.cache.set(key, computed, toSecondsRoundingUp(ttlInMs), TimeUnit.SECONDS);
            } else if (timeToLiveInMs > 0) {
                // As in put: an explicit time to live of 0 would mean "never expires" to Hazelcast.
                this.cache.set(key, computed, toSecondsRoundingUp(timeToLiveInMs), TimeUnit.SECONDS);
            } else {
                this.cache.set(key, computed);
            }
            return computed;
        } finally {
            this.cache.unlock(key);
        }
    }

    /** Returns the time to live in milliseconds, rejecting one bigger than the configured time to live. */
    private long checkTimeToLive(final long ttl, final TimeUnit ttlUnit) {
        long ttlInMs = TimeUnit.MILLISECONDS.convert(ttl, ttlUnit);
        if (timeToLiveInMs > 0 && timeToLiveInMs < ttlInMs) {
            throw new IllegalArgumentException("Single TTL can't be bigger than TTL defined in the configuration");
        }
        return ttlInMs;
    }

    @Override
    public Maybe<V> rxEvict(final K key) {
        return Maybe.defer(() -> Maybe.fromCompletionStage(this.cache.removeAsync(key)));
    }

    @Override
    public V evict(K key) {
        return cache.remove(key);
    }

    @Override
    public void clear() {
        cache.clear();
    }

    @Override
    public String addCacheListener(CacheListener<K, V> cacheListener) {
        UUID id = this.cache.addEntryListener(
            new MapListenerAdapter<K, V>() {
                @Override
                public void onEntryEvent(EntryEvent<K, V> event) {
                    switch (event.getEventType()) {
                        case ADDED:
                            cacheListener.onEntryAdded(event.getKey(), event.getValue());
                            break;
                        case REMOVED:
                        case EVICTED:
                            cacheListener.onEntryEvicted(event.getKey(), event.getOldValue());
                            break;
                        case UPDATED:
                            cacheListener.onEntryUpdated(event.getKey(), event.getOldValue(), event.getValue());
                            break;
                        case EXPIRED:
                            cacheListener.onEntryExpired(event.getKey(), event.getValue());
                            break;
                        case EVICT_ALL:
                        case CLEAR_ALL:
                        case MERGED:
                        case INVALIDATION:
                        case LOADED:
                        default:
                            break;
                    }
                }
            },
            true
        );

        return id.toString();
    }

    @Override
    public boolean removeCacheListener(final String cacheListenerId) {
        if (cacheListenerId == null) {
            return false;
        }
        try {
            return this.cache.removeEntryListener(UUID.fromString(cacheListenerId));
        } catch (IllegalArgumentException e) {
            // Not an id returned by addCacheListener, so no listener is registered under it
            return false;
        }
    }
}
