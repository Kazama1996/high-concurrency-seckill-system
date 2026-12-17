package com.kazama.redis_cache_demo.infra.bloomfilter;

import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnel;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;

@Slf4j
public abstract  class AbstractBloomFilterService<T> {

    private volatile BloomFilter<T> bloomFilter;

    // The filter a rebuild is filling; add() writes to it too, so an id added mid-rebuild survives the swap.
    private BloomFilter<T> rebuilding;

    private final Object swapLock = new Object();

    // Two concurrent rebuilds could swap in a filter that missed an add().
    private final Object rebuildLock = new Object();

    protected abstract String getFilterName();
    protected abstract long getExpectedInsertions();
    protected abstract double getFalsePositiveRate();
    protected abstract Funnel<T> getFunnel();

    protected abstract Collection<T> loadAllIds();

    @PostConstruct
    public void init() {
        log.info("[{}] initializing in-memory bloom filter...", getFilterName());
        rebuild();
        log.info("[{}] init success, capacity: {}, fpr: {}",
                getFilterName(), getExpectedInsertions(), getFalsePositiveRate());
    }

    public boolean mightContain(T id) {
        if (id == null) return false;

        boolean result = bloomFilter.mightContain(id);
        log.debug("[{}] check: {}, result: {}", getFilterName(), id, result);
        return result;
    }

    public void add(T id) {
        if (id == null) return;
        synchronized (swapLock) {
            put(id);
        }
        log.debug("[{}] added: {}", getFilterName(), id);
    }

    public void addAll(Iterable<T> ids) {
        if (ids == null) return;
        int count = 0;
        synchronized (swapLock) {
            for (T id : ids) {
                if (id != null) {
                    put(id);
                    count++;
                }
            }
        }
        log.debug("[{}] batch added: {} items", getFilterName(), count);
    }

    // Caller holds swapLock.
    private void put(T id) {
        bloomFilter.put(id);
        if (rebuilding != null) {
            rebuilding.put(id);
        }
    }

    /**
     * Fills a new filter, then swaps it in, so mightContain() never sees an empty or half-loaded one.
     */
    public void rebuild() {
        synchronized (rebuildLock) {
            log.info("[{}] rebuilding...", getFilterName());
            BloomFilter<T> fresh = BloomFilter.create(getFunnel(), getExpectedInsertions(), getFalsePositiveRate());

            synchronized (swapLock) {
                rebuilding = fresh;
            }
            try {
                // Outside swapLock so a slow DB read does not block add().
                Collection<T> ids = loadAllIds();
                ids.forEach(fresh::put);

                synchronized (swapLock) {
                    bloomFilter = fresh;
                    rebuilding = null;
                }
                log.info("[{}] rebuild complete, loaded {} ids", getFilterName(), ids.size());
            } finally {
                // If the load failed: stop writing to the abandoned filter.
                synchronized (swapLock) {
                    rebuilding = null;
                }
            }
        }
    }
}
