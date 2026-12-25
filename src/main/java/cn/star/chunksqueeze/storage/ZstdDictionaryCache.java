package cn.star.chunksqueeze.storage;

import cn.star.chunksqueeze.codec.ZstdDictionary;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

final class ZstdDictionaryCache {
    static final int DEFAULT_MAX_REGIONS = 64;

    private final int maxRegions;
    private final LinkedHashMap<IdentityKey, ZstdDictionary> entries = new LinkedHashMap<>(16, 0.75f, true);

    ZstdDictionaryCache(int maxRegions) {
        if (maxRegions < 1) throw new IllegalArgumentException("maxRegions must be positive");
        this.maxRegions = maxRegions;
    }

    // 命中后在同步块内立即 retain，防止并发驱逐导致原生句柄提前释放。
    synchronized ZstdDictionary acquire(CompactRegion region) {
        ZstdDictionary dict = entries.get(new IdentityKey(region));
        return dict == null ? null : dict.retain();
    }

    synchronized void put(CompactRegion region, ZstdDictionary dict) {
        if (dict == null) {
            remove(region);
            return;
        }
        IdentityKey key = new IdentityKey(region);
        ZstdDictionary previous = entries.put(key, dict.retain());
        if (previous != null) previous.release();
        while (entries.size() > maxRegions) {
            Iterator<Map.Entry<IdentityKey, ZstdDictionary>> iterator = entries.entrySet().iterator();
            Map.Entry<IdentityKey, ZstdDictionary> oldest = iterator.next();
            iterator.remove();
            oldest.getValue().release();
        }
    }

    synchronized void remove(CompactRegion region) {
        ZstdDictionary previous = entries.remove(new IdentityKey(region));
        if (previous != null) previous.release();
    }

    synchronized void clear() {
        for (ZstdDictionary dict : entries.values()) dict.release();
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    private static final class IdentityKey {
        private final CompactRegion region;
        private final int hash;

        private IdentityKey(CompactRegion region) {
            this.region = region;
            this.hash = System.identityHashCode(region);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            return this == obj || (obj instanceof IdentityKey other && this.region == other.region);
        }
    }
}
