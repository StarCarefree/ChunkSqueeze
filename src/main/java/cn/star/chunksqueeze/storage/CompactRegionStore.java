package cn.star.chunksqueeze.storage;

import cn.star.chunksqueeze.Config;
import cn.star.chunksqueeze.codec.ChunkCodec;
import cn.star.chunksqueeze.codec.HeightmapCodec;
import cn.star.chunksqueeze.codec.RegionStateDictionary;
import cn.star.chunksqueeze.codec.SectionCodec;
import cn.star.chunksqueeze.codec.ZstdCodec;
import cn.star.chunksqueeze.codec.ZstdDictionary;
import cn.star.chunksqueeze.migration.MigrationGate;
import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import net.minecraft.nbt.CompoundTag;
import cn.star.chunksqueeze.compat.NbtAccounter;
import cn.star.chunksqueeze.compat.NbtAccounterException;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.util.FastBufferedInputStream;
import net.minecraft.world.level.ChunkPos;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

public final class CompactRegionStore implements AutoCloseable {
    static final int ZSTD_DICT_MIN_CHUNKS = 16;
    static final int ZSTD_SAMPLE_BUDGET = 8 * 1024 * 1024;
    static final int ZSTD_MAX_SAMPLE_BYTES = 256 * 1024;
    static final int ZSTD_MAX_SAMPLE_CHUNKS = 128;
    private static final int READ_UNBOUNDED_NBT = Integer.MAX_VALUE - 8;

    private final Path folder;
    private final DictionaryCache<CompactRegion> dictionaryCache;
    private final ZstdDictionaryCache zstdDictionaryCache;
    private final LinkedHashMap<Long, CompactRegion> regions = new LinkedHashMap<>(16, .75f, true);
    private final Map<CompactRegion, long[]> attempted = new IdentityHashMap<>();
    private final java.util.concurrent.ConcurrentMap<Long, Long> regionActivity = new java.util.concurrent.ConcurrentHashMap<>();
    private long foregroundKey;
    private final BackgroundReencoder background;
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private final long backgroundId = NEXT_ID.incrementAndGet();
    private volatile boolean closed;
    private volatile boolean foregroundWriting;
    private volatile long lastForegroundNanos = System.nanoTime();
    private static final int MAX_OPEN = 64;
    private static final int MAX_BACKGROUND_COMPRESSED = 16 * 1024 * 1024;
    // 所有维度共用预算；句柄身份隔离迁移、重开后的旧字典。
    private static final DictionaryCache<CompactRegion> GLOBAL_DICTIONARIES = new DictionaryCache<>(
            DictionaryCache.defaultBudget(Runtime.getRuntime().maxMemory()), 64);
    private static final ZstdDictionaryCache GLOBAL_ZSTD_DICTIONARIES = new ZstdDictionaryCache(
            ZstdDictionaryCache.DEFAULT_MAX_REGIONS);

    private RegionStateDictionary dictionary(CompactRegion region) throws IOException {
        RegionStateDictionary dictionary = dictionaryCache.get(region);
        if (dictionary == null) {
            byte[] bytes = region.dictionary();
            dictionary = bytes == null ? RegionStateDictionary.create() : RegionStateDictionary.fromCompressed(bytes);
            dictionaryCache.put(region, dictionary);
        }
        return dictionary;
    }

    private ZstdDictionary acquireZstdDictionary(CompactRegion region) throws IOException {
        ZstdDictionary cached = zstdDictionaryCache.acquire(region);
        if (cached != null) return cached;
        byte[] bytes = region.dictionary();
        if (bytes == null) return null;
        ZstdDictionary loaded = ZstdDictionary.fromCompressed(bytes);
        zstdDictionaryCache.put(region, loaded);
        return loaded;
    }

    private void beginForeground(ChunkPos pos) throws IOException {
        if (closed) throw new IOException("Region storage is closed");
        foregroundWriting = true;
        foregroundKey = regionKey(pos);
        lastForegroundNanos = System.nanoTime();
    }

    private void endForeground() {
        long now = System.nanoTime();
        if (regions.containsKey(foregroundKey)) regionActivity.put(foregroundKey, now);
        lastForegroundNanos = now;
        foregroundWriting = false;
    }

    public synchronized ChunkCodec.Result writeEncoded(ChunkPos pos, CompoundTag original,
                                                       ChunkCodec.Options options) throws IOException {
        if (original != null && original.contains(HeightmapCodec.KEY)) {
            throw new IOException("Heightmap marker reached the state-encoded write API");
        }
        beginForeground(pos);
        try {
            long key = regionKey(pos);
            if (!regions.containsKey(key) && !owns(pos) && hasMca(pos)) {
                throw new IOException("Cannot overwrite an MCA with compact storage");
            }
            CompactRegion region = region(pos, true);
            if (region.dictionaryCodec() == CompactRegion.DICT_CODEC_ZSTD) {
                throw new IOException("Cannot mix state dictionary writes with a Zstd dictionary region");
            }
            RegionStateDictionary dictionary = dictionary(region);
            long previous = dictionary.revision();
            boolean committed = false;
            try {
                SectionCodec.Encoded encoded = SectionCodec.encodeForStorage(original, options, dictionary);
                CompoundTag tag = encoded.result().tag();
                int codec = encodedCodec(tag);
                byte[] changed = previous != dictionary.revision() ? dictionary.compressed() : null;
                region.writeWithDictionary(slot(pos), encoded.payload(), codec,
                        (int) (System.currentTimeMillis() / 1000L), changed, CompactRegion.DICT_CODEC_STATES);
                dictionaryCache.put(region, dictionary);
                committed = true;
                return encoded.result();
            } finally {
                // 未提交的追加不能在下一次写入中被误认为已持久化。
                if (!committed) dictionaryCache.remove(region);
            }
        } finally { endForeground(); }
    }

    public synchronized void writeDeferred(ChunkPos pos, CompoundTag original,
                                           ChunkCodec.Options options) throws IOException {
        if (original == null) { write(pos, null); return; }
        if (original.contains(ChunkCodec.KEY) || original.contains(SectionCodec.KEY)
                || original.contains(HeightmapCodec.KEY)) {
            throw new IOException("Encoded NBT reached the deferred write API");
        }
        beginForeground(pos);
        try {
            long key = regionKey(pos);
            if (!regions.containsKey(key) && !owns(pos) && hasMca(pos)) {
                throw new IOException("Cannot overwrite an MCA with compact storage");
            }
            CompactRegion region = region(pos, true);
            int timestamp = (int) (System.currentTimeMillis() / 1000L);
            if (isV3FastMode(region)) {
                ZstdCodec.compressNbtTo(original, ZstdCodec.FAST_LEVEL,
                        (buf, off, len) -> region.write(slot(pos), buf, off, len, CompactRegion.CODEC_ZSTD, timestamp));
            } else {
                byte[] payload = compress(original);
                region.write(slot(pos), payload, 2, timestamp);
            }
            // 原始完整 NBT 已提交；队列失败或饱和只影响后续空间优化。
            queueCandidate(regionKey(pos), region, slot(pos), options);
        } finally { endForeground(); }
    }

    private static boolean isV3FastMode(CompactRegion region) throws IOException {
        return region.version() == CompactRegion.LATEST_VERSION
                && region.dictionaryCodec() != CompactRegion.DICT_CODEC_STATES;
    }

    private static int encodedCodec(CompoundTag tag) {
        return tag.contains(SectionCodec.KEY) ? 5 : tag.contains(ChunkCodec.KEY)
                && tag.getCompound(ChunkCodec.KEY).getInt("version") == 2 ? 4 : 2;
    }

    private static byte[] compress(CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(bytes)))) {
            NbtIo.write(tag, output);
        }
        return bytes.toByteArray();
    }

    public CompactRegionStore(Path folder) { this(folder, GLOBAL_DICTIONARIES, GLOBAL_ZSTD_DICTIONARIES, null); }

    public CompactRegionStore(Path folder, BackgroundReencoder background) {
        this(folder, GLOBAL_DICTIONARIES, GLOBAL_ZSTD_DICTIONARIES, background);
    }

    CompactRegionStore(Path folder, DictionaryCache<CompactRegion> dictionaryCache) {
        this(folder, dictionaryCache, GLOBAL_ZSTD_DICTIONARIES, null);
    }

    CompactRegionStore(Path folder, DictionaryCache<CompactRegion> dictionaryCache,
                       ZstdDictionaryCache zstdDictionaryCache, BackgroundReencoder background) {
        this.folder = folder;
        this.dictionaryCache = dictionaryCache;
        this.zstdDictionaryCache = zstdDictionaryCache;
        this.background = background;
    }

    long backgroundId() { return backgroundId; }

    boolean backgroundReady(long key, long nowNanos, long quietNanos) {
        return !closed && !foregroundWriting
                && nowNanos - regionActivity.getOrDefault(key, lastForegroundNanos) >= quietNanos;
    }

    public synchronized boolean hasOpenRegion(ChunkPos pos) { return regions.containsKey(regionKey(pos)); }

    public synchronized boolean owns(ChunkPos pos) throws IOException {
        Path compact = compactPath(pos);
        boolean compactExists = Files.exists(compact);
        boolean ownerExists = Files.exists(CompactRegion.ownerPath(compact));
        boolean present = compactExists || ownerExists;
        if (compactExists != ownerExists) throw new IOException("Missing compact region or ownership file: " + compact);
        if (present && Files.exists(mcaPath(pos))) throw new IOException("Ambiguous MCA and compact region: " + compact);
        if (regions.containsKey(regionKey(pos)) && !present) throw new IOException("Open compact ownership files disappeared: " + compact);
        return present;
    }

    public boolean hasMca(ChunkPos pos) { return Files.exists(mcaPath(pos)); }

    public synchronized CompoundTag read(ChunkPos pos) throws IOException {
        CompactRegion region = region(pos, false);
        CompactRegion.Record record = region.read(slot(pos));
        if (record == null) return null;
        int codec = record.codec();
        CompoundTag tag;
        if (codec == CompactRegion.CODEC_ZSTD) {
            tag = ZstdCodec.readNbt(record.payload(), null, READ_UNBOUNDED_NBT);
        } else if (codec == CompactRegion.CODEC_ZSTD_DICT) {
            try (ZstdDictionary zstdDict = acquireZstdDictionary(region)) {
                if (zstdDict == null) throw new IOException("Zstd dictionary record is missing its dictionary");
                tag = ZstdCodec.readNbt(record.payload(), zstdDict, READ_UNBOUNDED_NBT);
            }
        } else {
            InputStream bytes = new ByteArrayInputStream(record.payload());
            InputStream decoded = switch (codec) {
                case 1 -> new GZIPInputStream(bytes);
                case 2, 4, 5 -> new InflaterInputStream(bytes);
                case 3 -> bytes;
                default -> throw new IOException("Unsupported compact compression");
            };
            try (var input = new DataInputStream(new FastBufferedInputStream(decoded))) {
                tag = NbtIo.read(input, NbtAccounter.unlimitedHeap());
                if (input.read() != -1) throw new IOException("Trailing compact chunk NBT");
            }
        }
        boolean hasSection = tag.contains(SectionCodec.KEY);
        boolean hasChunk = tag.contains(ChunkCodec.KEY);
        boolean hasHeightmap = tag.contains(HeightmapCodec.KEY);
        boolean sharedV2 = tag.contains(ChunkCodec.KEY, Tag.TAG_COMPOUND)
                && tag.getCompound(ChunkCodec.KEY).getInt("version") == 2;
        if (codec == 5) {
            if (!hasSection) throw new IOException("Section record is missing its marker");
        } else if (hasSection) {
            throw new IOException("Section marker requires compact codec 5");
        }
        if (codec == 4) {
            if (!sharedV2) throw new IOException("Shared record is missing its version 2 marker");
        } else if (codec != 5 && sharedV2) {
            throw new IOException("Shared marker requires compact codec 4");
        }
        if ((codec == CompactRegion.CODEC_ZSTD || codec == CompactRegion.CODEC_ZSTD_DICT) && (hasChunk || hasSection)) {
            throw new IOException("Zstd chunk record must not contain legacy state/section markers");
        }
        CompoundTag decoded;
        if (codec == 4 || codec == 5) {
            decoded = SectionCodec.decodeInPlace(tag, dictionary(region));
        } else if (hasChunk) {
            decoded = ChunkCodec.decodeInPlace(tag, null);
        } else {
            decoded = tag;
        }
        decoded = HeightmapCodec.decodeInPlace(decoded);
        if (hasSection || hasChunk || hasHeightmap) StorageGuard.decoded();
        if ((codec == 2 && !hasChunk) || (codec == CompactRegion.CODEC_ZSTD && isV3FastMode(region))) {
            queueCandidate(regionKey(pos), region, slot(pos), configuredOptions());
        }
        return decoded;
    }

    public synchronized void write(ChunkPos pos, CompoundTag tag) throws IOException {
        beginForeground(pos);
        try {
            long key = regionKey(pos);
            if (!regions.containsKey(key) && !owns(pos) && hasMca(pos)) {
                throw new IOException("Cannot overwrite an MCA with compact storage");
            }
            CompactRegion region = region(pos, true);
            byte[] payload = null;
            if (tag != null) {
                if (tag.contains(SectionCodec.KEY) || tag.contains(HeightmapCodec.KEY)
                        || tag.contains(ChunkCodec.KEY) && tag.getCompound(ChunkCodec.KEY).getInt("version") == 2) {
                    throw new IOException("Shared marker requires the dictionary-aware write API");
                }
                payload = compress(tag);
            }
            region.write(slot(pos), payload, 2, (int) (System.currentTimeMillis() / 1000L));
        } finally { endForeground(); }
    }

    private static ChunkCodec.Options configuredOptions() {
        return new ChunkCodec.Options(Config.minimumSaving, Config.requireSectorSaving);
    }

    private void queueCandidate(long key, CompactRegion region, int slot, ChunkCodec.Options options) throws IOException {
        if (background == null) return;
        int codec = region.codec(slot);
        boolean candidate = codec == 2 || (codec == CompactRegion.CODEC_ZSTD && isV3FastMode(region));
        if (candidate && attempted.get(region)[slot] != region.chunkGeneration(slot)) {
            background.offer(this, key, region, slot, options);
        }
    }

    private CompactRegion region(ChunkPos pos, boolean create) throws IOException {
        if (closed) throw new IOException("Region storage is closed");
        long key = regionKey(pos);
        CompactRegion cached = regions.get(key);
        if (cached != null) return cached;
        owns(pos);
        if (regions.size() >= MAX_OPEN) {
            Iterator<Map.Entry<Long, CompactRegion>> iterator = regions.entrySet().iterator();
            Map.Entry<Long, CompactRegion> oldest = iterator.next();
            iterator.remove();
            closeChecked(oldest.getKey(), oldest.getValue());
        }
        CompactRegion opened = CompactRegion.open(compactPath(pos), pos.getRegionX(), pos.getRegionZ(), create);
        regions.put(key, opened);
        regionActivity.put(key, System.nanoTime());
        if (background != null) {
            attempted.put(opened, new long[1024]);
            // 停服或队列满时留下的未优化记录，在区域下次打开时恢复优化请求。
            background.offerRegion(this, key, opened, opened.reencodeCandidateSlots(), configuredOptions());
        }
        return opened;
    }

    public synchronized void closeRegion(int regionX, int regionZ) throws IOException {
        long key = ChunkPos.asLong(regionX, regionZ);
        CompactRegion cached = regions.remove(key);
        if (cached != null) closeChecked(key, cached);
    }

    private void checkOwnership(long key) throws IOException {
        ChunkPos pos = new ChunkPos((int) key * 32, (int) (key >>> 32) * 32);
        if (!owns(pos)) throw new IOException("Open compact ownership files disappeared: " + compactPath(pos));
    }

    private void closeChecked(long key, CompactRegion region) throws IOException {
        if (background != null) background.cancel(this, region);
        attempted.remove(region);
        regionActivity.remove(key);
        dictionaryCache.remove(region);
        zstdDictionaryCache.remove(region);
        try { checkOwnership(key); }
        catch (IOException | RuntimeException failure) {
            try { region.close(); } catch (IOException | RuntimeException close) { failure.addSuppressed(close); }
            throw failure;
        }
        region.close();
    }

    public synchronized void flush() throws IOException {
        if (closed) throw new IOException("Region storage is closed");
        for (Map.Entry<Long, CompactRegion> entry : regions.entrySet()) {
            checkOwnership(entry.getKey());
            entry.getValue().flush();
            entry.getValue().compactIfWasteful();
        }
    }

    boolean compactAfterReencode(long key, CompactRegion expected, BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) return false;
        try (var ignored = MigrationGate.region(folder, (int) key, (int) (key >>> 32))) {
            synchronized (this) {
                if (cancelled.getAsBoolean() || closed || regions.get(key) != expected) return false;
                StorageGuard.check();
                checkOwnership(key);
                return expected.compactIfWasteful();
            }
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        if (background != null) background.cancel(this);
        IOException failure = null;
        try {
            for (Map.Entry<Long, CompactRegion> entry : regions.entrySet()) {
                try { closeChecked(entry.getKey(), entry.getValue()); }
                catch (IOException | RuntimeException exception) {
                    IOException io = exception instanceof IOException e ? e : new IOException("Region close failed", exception);
                    if (failure == null) failure = io;
                    else failure.addSuppressed(io);
                }
            }
        } finally { regions.clear(); attempted.clear(); regionActivity.clear(); }
        if (failure != null) throw failure;
    }

    static final class ReencodeContext implements AutoCloseable {
        CompactRegion region;
        long dictionaryGeneration;
        RegionStateDictionary dictionary;
        ZstdDictionary zstdDictionary;
        ZstdDictCompress zstdFastCompressor;
        ZstdDictCompress zstdCompactCompressor;
        CompactRegion pendingZstdRegion;
        ZstdDictionary pendingZstdDict;
        ZstdDictCompress pendingZstdFast;
        ZstdDictCompress pendingZstdCompact;
        CompactRegion failedTrainRegion;
        int failedTrainActiveCount;

        void clearPendingZstd() {
            if (pendingZstdCompact != null) { pendingZstdCompact.close(); pendingZstdCompact = null; }
            if (pendingZstdFast != null) { pendingZstdFast.close(); pendingZstdFast = null; }
            if (pendingZstdDict != null) { pendingZstdDict.release(); pendingZstdDict = null; }
            pendingZstdRegion = null;
        }

        void stashPendingZstd(CompactRegion region, ZstdDictionary dictionary,
                              ZstdDictCompress fast, ZstdDictCompress compact) {
            clearPendingZstd();
            this.pendingZstdRegion = region;
            this.pendingZstdDict = dictionary;
            this.pendingZstdFast = fast;
            this.pendingZstdCompact = compact;
        }

        void clearZstd() {
            clearPendingZstd();
            if (zstdCompactCompressor != null) { zstdCompactCompressor.close(); zstdCompactCompressor = null; }
            if (zstdFastCompressor != null) { zstdFastCompressor.close(); zstdFastCompressor = null; }
            if (zstdDictionary != null) { zstdDictionary.release(); zstdDictionary = null; }
        }

        void bindZstd(CompactRegion region, long dictionaryGeneration, ZstdDictionary dictionary,
                      ZstdDictCompress fast, ZstdDictCompress compact) {
            if (pendingZstdDict == dictionary) {
                pendingZstdRegion = null;
                pendingZstdDict = null;
                pendingZstdFast = null;
                pendingZstdCompact = null;
            }
            clearZstd();
            this.region = region;
            this.dictionaryGeneration = dictionaryGeneration;
            this.zstdDictionary = dictionary;
            this.zstdFastCompressor = fast;
            this.zstdCompactCompressor = compact;
        }

        @Override
        public void close() {
            clearZstd();
        }
    }

    record ReencodeSnapshot(CompactRegion region, int slot, long generation, long dictionaryGeneration,
                            int timestamp, byte[] payload, byte[] dictionary, boolean refreshDictionary) {}
    record ReencodePrepared(ReencodeSnapshot snapshot, ReencodeContext context,
                            SectionCodec.Encoded encoded, byte[] changedDictionary) {}

    private record ZstdChunkSnapshot(CompactRegion region, int slot, long generation, long dictionaryGeneration,
                                     int timestamp, int codec, byte[] payload, int dictCodec,
                                     int activeChunkCount, boolean needTrain, List<RawSample> trainSamples) {}
    private record RawSample(int codec, byte[] payload) {}

    ReencodeSnapshot snapshotForReencode(long key, CompactRegion expected, int slot,
                                         ReencodeContext context) throws IOException {
        try (var ignored = MigrationGate.region(folder, (int) key, (int) (key >>> 32))) {
            synchronized (this) {
                if (closed || regions.get(key) != expected) return null;
                StorageGuard.check();
                checkOwnership(key);
                if (expected.codec(slot) != 2) return null;
                long generation = expected.chunkGeneration(slot);
                long[] tried = attempted.get(expected);
                if (tried[slot] == generation) return null;
                tried[slot] = generation;
                if (expected.payloadLength(slot) > MAX_BACKGROUND_COMPRESSED) {
                    background.completed(false);
                    return null;
                }
                CompactRegion.Record record = expected.read(slot);
                long dictionaryGeneration = expected.dictionaryGeneration();
                boolean refresh = context.dictionary == null || context.region != expected
                        || context.dictionaryGeneration != dictionaryGeneration;
                return new ReencodeSnapshot(expected, slot, generation, dictionaryGeneration, record.timestamp(),
                        record.payload(), refresh ? expected.dictionary() : null, refresh);
            }
        }
    }

    ReencodePrepared prepareReencode(ReencodeSnapshot snapshot, ReencodeContext context,
                                      ChunkCodec.Options options) throws IOException {
        CompoundTag original;
        try (var input = new DataInputStream(new FastBufferedInputStream(
                new InflaterInputStream(new ByteArrayInputStream(snapshot.payload))))) {
            // 大于后台预算的合法普通 NBT 保持原样，不能因可选优化而拒绝保存。
            original = NbtIo.read(input, NbtAccounter.create(ChunkCodec.MAX_BYTES));
            if (input.read() != -1) throw new IOException("Trailing compact chunk NBT");
        } catch (NbtAccounterException oversized) { return null; }
        if (original.contains(ChunkCodec.KEY) || original.contains(SectionCodec.KEY)
                || original.contains(HeightmapCodec.KEY)
                || !original.contains("Status", Tag.TAG_STRING) || original.getString("Status").isEmpty()
                || !original.contains("sections", Tag.TAG_LIST)) return null;
        if (snapshot.refreshDictionary) {
            context.region = snapshot.region;
            context.dictionaryGeneration = snapshot.dictionaryGeneration;
            context.dictionary = snapshot.dictionary == null ? RegionStateDictionary.create()
                    : RegionStateDictionary.fromCompressed(snapshot.dictionary);
        }
        long revision = context.dictionary.revision();
        SectionCodec.Encoded encoded = SectionCodec.encodeForStorage(original, options, context.dictionary);
        int oldBytes = snapshot.payload.length, newBytes = encoded.payload().length;
        // 还要对照已经落盘的载荷，避免 NBT 键迭代顺序变化误判收益。
        if (!encoded.result().optimized() || newBytes >= oldBytes || oldBytes - newBytes < options.minimumSaving()
                || options.requireSectorSaving() && ChunkCodec.allocatedBytes(newBytes, 512, 0)
                >= ChunkCodec.allocatedBytes(oldBytes, 512, 0)) {
            if (revision != context.dictionary.revision()) context.dictionary = null;
            return null;
        }
        byte[] changed = revision != context.dictionary.revision() ? context.dictionary.compressed() : null;
        return new ReencodePrepared(snapshot, context, encoded, changed);
    }

    boolean publishReencode(long key, ReencodePrepared prepared, ChunkCodec.Options options,
                            BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) return false;
        ReencodeSnapshot snapshot = prepared.snapshot;
        try (var ignored = MigrationGate.region(folder, (int) key, (int) (key >>> 32))) {
            synchronized (this) {
                if (cancelled.getAsBoolean() || closed || regions.get(key) != snapshot.region) return false;
                StorageGuard.check();
                checkOwnership(key);
                CompactRegion region = snapshot.region;
                if (region.chunkGeneration(snapshot.slot) != snapshot.generation || region.codec(snapshot.slot) != 2) return false;
                if (region.dictionaryGeneration() != snapshot.dictionaryGeneration) {
                    attempted.get(region)[snapshot.slot] = 0;
                    queueCandidate(key, region, snapshot.slot, options);
                    return false;
                }
                boolean committed = false;
                try {
                    region.writeWithDictionary(snapshot.slot, prepared.encoded.payload(),
                            encodedCodec(prepared.encoded.result().tag()), snapshot.timestamp,
                            prepared.changedDictionary, CompactRegion.DICT_CODEC_STATES);
                    prepared.context.dictionaryGeneration = region.dictionaryGeneration();
                    attempted.get(region)[snapshot.slot] = region.chunkGeneration(snapshot.slot);
                    committed = true;
                } finally {
                    // 字典未改变时保留读缓存；不共享后台可变字典或未提交编号。
                    if (!committed || prepared.changedDictionary != null) dictionaryCache.remove(region);
                    if (!committed) prepared.context.dictionary = null;
                }
                StorageGuard.encoded(new ChunkCodec.Result(prepared.encoded.result().tag(), snapshot.payload.length,
                        prepared.encoded.payload().length, prepared.encoded.result().encoding()), 512, 0);
                return true;
            }
        }
    }

    void reencodeBatch(long key, CompactRegion expected, BitSet slots, ChunkCodec.Options options,
                       BooleanSupplier cancelled) throws IOException {
        reencodeOrderedBatch(key, expected, slots.stream().toArray(), options, cancelled);
    }

    void reencodeOrderedBatch(long key, CompactRegion expected, int[] slots, ChunkCodec.Options options,
                              BooleanSupplier cancelled) throws IOException {
        reencodeOrderedBatchWithResult(key, expected, slots, options, cancelled);
    }

    boolean reencodeOrderedBatchWithResult(long key, CompactRegion expected, int[] slots, ChunkCodec.Options options,
                                           BooleanSupplier cancelled) throws IOException {
        boolean v3Fast;
        try (var ignored = MigrationGate.region(folder, (int) key, (int) (key >>> 32))) {
            synchronized (this) {
                if (cancelled.getAsBoolean() || closed || regions.get(key) != expected) return false;
                StorageGuard.check();
                checkOwnership(key);
                v3Fast = isV3FastMode(expected);
            }
        }
        try (ReencodeContext context = new ReencodeContext()) {
            return v3Fast
                    ? reencodeZstdBatch(key, expected, slots, options, cancelled, context)
                    : reencodeStateBatch(key, expected, slots, options, cancelled, context);
        }
    }

    private boolean reencodeStateBatch(long key, CompactRegion expected, int[] slots, ChunkCodec.Options options,
                                       BooleanSupplier cancelled, ReencodeContext context) throws IOException {
        boolean anyPublished = false;
        for (int slot : slots) {
            if (cancelled.getAsBoolean()) break;
            ReencodeSnapshot snapshot = snapshotForReencode(key, expected, slot, context);
            if (snapshot == null) continue;
            if (cancelled.getAsBoolean()) break;
            ReencodePrepared prepared = prepareReencode(snapshot, context, options);
            boolean published = prepared != null && publishReencode(key, prepared, options, cancelled);
            if (prepared != null && !published) context.dictionary = null;
            if (published) anyPublished = true;
            if (background != null) background.completed(published);
        }
        return anyPublished;
    }

    private boolean reencodeZstdBatch(long key, CompactRegion expected, int[] slots, ChunkCodec.Options options,
                                      BooleanSupplier cancelled, ReencodeContext context) throws IOException {
        boolean anyPublished = false;
        for (int slot : slots) {
            if (cancelled.getAsBoolean()) break;
            ZstdChunkSnapshot snapshot = snapshotForZstdReencode(key, expected, slot, context);
            if (snapshot == null) continue;
            if (cancelled.getAsBoolean()) break;

            boolean published;
            if (snapshot.needTrain) {
                published = trainAndPublishFirstZstdDict(key, snapshot, options, cancelled, context);
            } else {
                published = reencodeSingleZstdChunk(key, snapshot, options, cancelled, context);
            }
            if (published) anyPublished = true;
            if (background != null) background.completed(published);
        }
        return anyPublished;
    }

    private ZstdChunkSnapshot snapshotForZstdReencode(long key, CompactRegion expected, int slot,
                                                      ReencodeContext context) throws IOException {
        try (var ignored = MigrationGate.region(folder, (int) key, (int) (key >>> 32))) {
            synchronized (this) {
                if (closed || regions.get(key) != expected) return null;
                StorageGuard.check();
                checkOwnership(key);
                if (!isV3FastMode(expected)) return null;
                int codec = expected.codec(slot);
                if (codec != 2 && codec != CompactRegion.CODEC_ZSTD) return null;
                long generation = expected.chunkGeneration(slot);
                long[] tried = attempted.get(expected);
                if (tried[slot] == generation) return null;
                tried[slot] = generation;
                if (expected.payloadLength(slot) > MAX_BACKGROUND_COMPRESSED) {
                    if (background != null) background.completed(false);
                    return null;
                }
                CompactRegion.Record record = expected.read(slot);
                int dictCodec = expected.dictionaryCodec();
                long dictGen = expected.dictionaryGeneration();
                int activeCount = expected.activeChunkCount();
                boolean hasPending = dictCodec == 0 && context.pendingZstdRegion == expected
                        && context.pendingZstdDict != null;
                boolean trainSkipped = context.failedTrainRegion == expected
                        && context.failedTrainActiveCount == activeCount;
                boolean needTrain = dictCodec == 0 && !trainSkipped && activeCount >= ZSTD_DICT_MIN_CHUNKS;
                List<RawSample> trainSamples = null;
                if (needTrain && !hasPending) {
                    trainSamples = collectCompressedSamples(expected);
                } else if (dictCodec == CompactRegion.DICT_CODEC_ZSTD
                        && (context.zstdDictionary == null || context.region != expected
                        || context.dictionaryGeneration != dictGen)) {
                    ZstdDictionary zstdDict = acquireZstdDictionary(expected);
                    if (zstdDict != null) {
                        ZstdDictCompress fast = zstdDict.newCompressor(ZstdCodec.FAST_LEVEL);
                        ZstdDictCompress compact = zstdDict.newCompressor(ZstdCodec.COMPACT_LEVEL);
                        context.bindZstd(expected, dictGen, zstdDict, fast, compact);
                    }
                }
                return new ZstdChunkSnapshot(expected, slot, generation, dictGen,
                        record.timestamp(), codec, record.payload(), dictCodec, activeCount, needTrain, trainSamples);
            }
        }
    }

    private static List<RawSample> collectCompressedSamples(CompactRegion region) throws IOException {
        List<RawSample> samples = new ArrayList<>();
        int compressedTotal = 0;
        for (int s = 0; s < 1024 && samples.size() < ZSTD_MAX_SAMPLE_CHUNKS; s++) {
            int codec = region.codec(s);
            if (codec != 1 && codec != 2 && codec != 3 && codec != CompactRegion.CODEC_ZSTD) continue;
            int len = region.payloadLength(s);
            if (len > MAX_BACKGROUND_COMPRESSED) continue;
            CompactRegion.Record record = region.read(s);
            if (record != null) {
                samples.add(new RawSample(record.codec(), record.payload()));
                compressedTotal += len;
                if (compressedTotal >= ZSTD_SAMPLE_BUDGET) break;
            }
        }
        return samples;
    }

    private boolean trainAndPublishFirstZstdDict(long key, ZstdChunkSnapshot snapshot,
                                                 ChunkCodec.Options options, BooleanSupplier cancelled,
                                                 ReencodeContext context) throws IOException {
        CompoundTag original = decodeRawForReencode(snapshot.payload, snapshot.codec);
        if (original == null) return false;
        ZstdDictionary trained;
        ZstdDictCompress fast = null;
        ZstdDictCompress compact = null;
        boolean reusedPending = context.pendingZstdRegion == snapshot.region && context.pendingZstdDict != null;
        if (reusedPending) {
            trained = context.pendingZstdDict;
            fast = context.pendingZstdFast;
            compact = context.pendingZstdCompact;
        } else {
            List<byte[]> samples = decompressTrainingSamples(snapshot.trainSamples);
            trained = ZstdDictionary.train(samples, ZstdDictionary.DEFAULT_DICT_BYTES);
            if (trained == null) {
                context.failedTrainRegion = snapshot.region;
                context.failedTrainActiveCount = snapshot.activeChunkCount;
                return reencodeSingleZstdChunk(key, snapshot, options, cancelled, context);
            }
        }
        boolean boundToContext = false;
        boolean stashed = reusedPending;
        try {
            if (!reusedPending) {
                fast = trained.newCompressor(ZstdCodec.FAST_LEVEL);
                compact = trained.newCompressor(ZstdCodec.COMPACT_LEVEL);
            }
            ZstdCodec.FastEncodeResult encoded = ZstdCodec.encodeCompact(original, fast, compact);
            byte[] compressedDict = trained.compressed();
            if (cancelled.getAsBoolean()) return false;
            try (var ignored = MigrationGate.region(folder, (int) key, (int) (key >>> 32))) {
                synchronized (this) {
                    if (cancelled.getAsBoolean() || closed || regions.get(key) != snapshot.region) return false;
                    StorageGuard.check();
                    checkOwnership(key);
                    CompactRegion region = snapshot.region;
                    if (!isV3FastMode(region)) return false;
                    if (region.dictionaryGeneration() != 0 || region.dictionaryCodec() != 0) {
                        context.clearPendingZstd();
                        stashed = false;
                        attempted.get(region)[snapshot.slot] = 0;
                        queueCandidate(key, region, snapshot.slot, options);
                        return false;
                    }
                    if (region.chunkGeneration(snapshot.slot) != snapshot.generation) {
                        // 首槽位被并发覆写时暂存刚训练好的字典，供下一槽位直接发布。
                        if (!reusedPending) {
                            context.stashPendingZstd(region, trained, fast, compact);
                            stashed = true;
                        }
                        return false;
                    }
                    region.writeWithDictionary(snapshot.slot, encoded.payload(), CompactRegion.CODEC_ZSTD_DICT,
                            snapshot.timestamp, compressedDict, CompactRegion.DICT_CODEC_ZSTD);
                    long dictGen = region.dictionaryGeneration();
                    attempted.get(region)[snapshot.slot] = region.chunkGeneration(snapshot.slot);
                    zstdDictionaryCache.put(region, trained);
                    context.bindZstd(region, dictGen, trained, fast, compact);
                    boundToContext = true;
                    // 字典发布后将区域内其余非字典槽位重新入队升级为 codec 7。
                    BitSet remaining = region.reencodeCandidateSlots();
                    remaining.clear(snapshot.slot);
                    long[] tried = attempted.get(region);
                    for (int s = remaining.nextSetBit(0); s >= 0; s = remaining.nextSetBit(s + 1)) {
                        tried[s] = 0;
                    }
                    if (background != null && !remaining.isEmpty()) {
                        background.offerRegion(this, key, region, remaining, options);
                    }
                    return true;
                }
            }
        } finally {
            if (!boundToContext && !stashed) {
                if (compact != null) compact.close();
                if (fast != null) fast.close();
                trained.release();
            }
        }
    }

    private boolean reencodeSingleZstdChunk(long key, ZstdChunkSnapshot snapshot,
                                            ChunkCodec.Options options, BooleanSupplier cancelled,
                                            ReencodeContext context) throws IOException {
        CompoundTag original = decodeRawForReencode(snapshot.payload, snapshot.codec);
        if (original == null) return false;
        boolean hasDict = snapshot.dictCodec == CompactRegion.DICT_CODEC_ZSTD
                && context.zstdDictionary != null && context.region == snapshot.region
                && context.dictionaryGeneration == snapshot.dictionaryGeneration;
        ZstdCodec.FastEncodeResult encoded = ZstdCodec.encodeCompact(
                original,
                hasDict ? context.zstdFastCompressor : null,
                hasDict ? context.zstdCompactCompressor : null);
        int targetCodec = hasDict ? CompactRegion.CODEC_ZSTD_DICT : CompactRegion.CODEC_ZSTD;
        int oldBytes = snapshot.payload.length;
        int newBytes = encoded.payload().length;
        int unit = CompactRegion.V3_UNIT;
        if (newBytes >= oldBytes || oldBytes - newBytes < options.minimumSaving()
                || (options.requireSectorSaving()
                && ChunkCodec.allocatedBytes(newBytes, unit, 0) >= ChunkCodec.allocatedBytes(oldBytes, unit, 0))) {
            return false;
        }
        if (cancelled.getAsBoolean()) return false;
        try (var ignored = MigrationGate.region(folder, (int) key, (int) (key >>> 32))) {
            synchronized (this) {
                if (cancelled.getAsBoolean() || closed || regions.get(key) != snapshot.region) return false;
                StorageGuard.check();
                checkOwnership(key);
                CompactRegion region = snapshot.region;
                if (!isV3FastMode(region) || region.chunkGeneration(snapshot.slot) != snapshot.generation) {
                    return false;
                }
                int codec = region.codec(snapshot.slot);
                if (codec != 2 && codec != CompactRegion.CODEC_ZSTD) return false;
                if (region.dictionaryGeneration() != snapshot.dictionaryGeneration) {
                    attempted.get(region)[snapshot.slot] = 0;
                    queueCandidate(key, region, snapshot.slot, options);
                    return false;
                }
                region.write(snapshot.slot, encoded.payload(), targetCodec, snapshot.timestamp);
                attempted.get(region)[snapshot.slot] = region.chunkGeneration(snapshot.slot);
                return true;
            }
        }
    }

    private static List<byte[]> decompressTrainingSamples(List<RawSample> rawSamples) {
        List<byte[]> samples = new ArrayList<>();
        if (rawSamples == null) return samples;
        int total = 0;
        for (RawSample sample : rawSamples) {
            if (total >= ZSTD_SAMPLE_BUDGET) break;
            try {
                byte[] nbt = decompressSampleBytes(sample.payload, sample.codec);
                if (nbt == null || nbt.length == 0) continue;
                int len = Math.min(nbt.length, Math.min(ZSTD_MAX_SAMPLE_BYTES, ZSTD_SAMPLE_BUDGET - total));
                if (len <= 0) break;
                samples.add(len == nbt.length ? nbt : Arrays.copyOf(nbt, len));
                total += len;
            } catch (IOException ignored) {
                // 跳过异常样本，不因采样阶段失败阻塞常规压缩。
            }
        }
        return samples;
    }

    private static byte[] decompressSampleBytes(byte[] payload, int codec) throws IOException {
        if (codec == CompactRegion.CODEC_ZSTD) {
            long contentSize = Zstd.getFrameContentSize(payload);
            if (contentSize < 0 || contentSize > ChunkCodec.MAX_BYTES) return null;
            return ZstdCodec.decompress(payload, null, ChunkCodec.MAX_BYTES);
        }
        InputStream bytes = new ByteArrayInputStream(payload);
        InputStream decoded = switch (codec) {
            case 1 -> new GZIPInputStream(bytes);
            case 2 -> new InflaterInputStream(bytes);
            case 3 -> bytes;
            default -> null;
        };
        if (decoded == null) return null;
        try (InputStream in = new FastBufferedInputStream(decoded)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(payload.length * 4, ZSTD_MAX_SAMPLE_BYTES));
            byte[] buf = new byte[8192];
            int total = 0;
            while (total < ZSTD_MAX_SAMPLE_BYTES) {
                int read = in.read(buf, 0, Math.min(buf.length, ZSTD_MAX_SAMPLE_BYTES - total));
                if (read <= 0) break;
                out.write(buf, 0, read);
                total += read;
            }
            return out.toByteArray();
        }
    }

    private static CompoundTag decodeRawForReencode(byte[] payload, int codec) throws IOException {
        CompoundTag original;
        try {
            if (codec == CompactRegion.CODEC_ZSTD) {
                // 超过后台 64 MiB 预算的合法大块安全跳过，绝不触发 StorageGuard.fail。
                long contentSize = Zstd.getFrameContentSize(payload);
                if (contentSize < 0 || contentSize > ChunkCodec.MAX_BYTES) return null;
                original = ZstdCodec.readNbt(payload, null, ChunkCodec.MAX_BYTES);
            } else if (codec == 2) {
                try (var input = new DataInputStream(new FastBufferedInputStream(
                        new InflaterInputStream(new ByteArrayInputStream(payload))))) {
                    original = NbtIo.read(input, NbtAccounter.create(ChunkCodec.MAX_BYTES));
                    if (input.read() != -1) throw new IOException("Trailing compact chunk NBT");
                }
            } else {
                return null;
            }
        } catch (NbtAccounterException oversized) {
            return null;
        }
        if (original.contains(ChunkCodec.KEY) || original.contains(SectionCodec.KEY)) {
            return null;
        }
        if (original.contains(HeightmapCodec.KEY)) {
            original = HeightmapCodec.decodeInPlace(original);
        }
        return original;
    }

    private Path compactPath(ChunkPos pos) { return folder.resolve("r." + pos.getRegionX() + "." + pos.getRegionZ() + ".cqs"); }
    private Path mcaPath(ChunkPos pos) { return folder.resolve("r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca"); }
    private static long regionKey(ChunkPos pos) { return ChunkPos.asLong(pos.getRegionX(), pos.getRegionZ()); }
    private static int slot(ChunkPos pos) { return pos.getRegionLocalX() + 32 * pos.getRegionLocalZ(); }
}
