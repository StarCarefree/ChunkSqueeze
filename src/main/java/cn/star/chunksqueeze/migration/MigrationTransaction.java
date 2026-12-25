package cn.star.chunksqueeze.migration;

import cn.star.chunksqueeze.codec.ChunkCodec;
import cn.star.chunksqueeze.codec.HeightmapCodec;
import cn.star.chunksqueeze.codec.RegionStateDictionary;
import cn.star.chunksqueeze.codec.SectionCodec;
import cn.star.chunksqueeze.codec.ZstdCodec;
import cn.star.chunksqueeze.codec.ZstdDictionary;
import cn.star.chunksqueeze.storage.CompactRegion;
import com.github.luben.zstd.ZstdDictCompress;
import cn.star.chunksqueeze.compat.NbtAccounter;
import cn.star.chunksqueeze.compat.NbtAccounterException;
import net.minecraft.nbt.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

import static cn.star.chunksqueeze.migration.McaSnapshot.*;

public final class MigrationTransaction {
    private static final byte[] MAGIC = "CSQMIG01".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEADER_MAGIC = "CSQREG01".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] OWNER_MAGIC = "CSQOWN01".getBytes(StandardCharsets.US_ASCII);
    private static final int JOURNAL_V1_BYTES = 88;
    private static final int JOURNAL_V2_BYTES = 104;
    private MigrationTransaction() {}

    public enum PublishResult { COMMITTED, CHANGED, NO_GAIN, CANCELLED, UP_TO_DATE }
    public enum Recovery { NONE, ROLLED_BACK, COMMITTED }
    public static final class Cancelled extends IOException {
        public Cancelled() { super("Region migration cancelled"); }
    }
    public static final class Prepared {
        private final McaSnapshot source;
        private final Path directory;
        private final UUID regionId, transactionId;
        private final long compactBytes;
        private Prepared(McaSnapshot source, Path directory, UUID regionId, long compactBytes, UUID transactionId) {
            this.source = source;
            this.directory = directory;
            this.regionId = regionId;
            this.compactBytes = compactBytes;
            this.transactionId = transactionId;
        }
        public McaSnapshot source() { return source; }
        public Path directory() { return directory; }
        public UUID regionId() { return regionId; }
        public long compactBytes() { return compactBytes; }
        public UUID transactionId() { return transactionId; }
    }
    public static final class PreparedUpgrade {
        private final CqsSnapshot source;
        private final Path directory;
        private final UUID targetRegionId, transactionId;
        private final long compactBytes;
        private final boolean dictTrained, anyCodecUpgraded, formatUpgrade;
        private PreparedUpgrade(CqsSnapshot source, Path directory, UUID targetRegionId, long compactBytes,
                                UUID transactionId, boolean dictTrained, boolean anyCodecUpgraded,
                                boolean formatUpgrade) {
            this.source = source;
            this.directory = directory;
            this.targetRegionId = targetRegionId;
            this.compactBytes = compactBytes;
            this.transactionId = transactionId;
            this.dictTrained = dictTrained;
            this.anyCodecUpgraded = anyCodecUpgraded;
            this.formatUpgrade = formatUpgrade;
        }
        public CqsSnapshot source() { return source; }
        public Path directory() { return directory; }
        public UUID targetRegionId() { return targetRegionId; }
        public long compactBytes() { return compactBytes; }
        public UUID transactionId() { return transactionId; }
        public boolean dictTrained() { return dictTrained; }
        public boolean anyCodecUpgraded() { return anyCodecUpgraded; }
        public boolean formatUpgrade() { return formatUpgrade; }
    }
    private record Journal(int version, UUID transactionId, UUID targetRegionId, UUID sourceRegionId,
                           int x, int z, byte[] fingerprint) {
        UUID regionId() { return targetRegionId; }
    }

    enum Stage { JOURNAL_CREATED, JOURNAL_FORCED, JOURNAL_PUBLISHED, MCA_MOVED, OWNER_MOVED, CQS_MOVED, ORIGINAL_DELETED, ORIGINALS_REMOVED }
    @FunctionalInterface interface FaultInjector { void after(Stage stage) throws IOException; }
    enum UpgradeStage { JOURNAL_CREATED, JOURNAL_FORCED, JOURNAL_PUBLISHED, SOURCE_CQS_MOVED, SOURCE_OWNER_MOVED, TARGET_OWNER_MOVED, TARGET_CQS_MOVED, ORIGINAL_DELETED, ORIGINALS_REMOVED }
    @FunctionalInterface interface UpgradeFaultInjector { void after(UpgradeStage stage) throws IOException; }

    public static Prepared prepare(McaSnapshot snapshot, ChunkCodec.Options options,
                                   boolean encodeStates, BooleanSupplier cancelled) throws IOException {
        return prepare(snapshot, options, encodeStates, cancelled, stage -> {});
    }

    static Prepared prepare(McaSnapshot snapshot, ChunkCodec.Options options, boolean encodeStates,
                            BooleanSupplier cancelled, CompactRegion.BuildFaultInjector faults) throws IOException {
        Objects.requireNonNull(options);
        checkCancelled(cancelled);
        UUID transactionId = UUID.randomUUID();
        Path directory = transactionDirectory(snapshot.folder(), transactionId);
        checkPath(directory);
        Files.createDirectories(directory.getParent());
        Files.createDirectory(directory);
        Path prepared = Files.createDirectory(directory.resolve("prepared"));
        Path target = compactPath(prepared, snapshot.regionX(), snapshot.regionZ());
        try {
            UUID regionId;
            int[] timestamps = snapshot.timestamps();
            List<McaSnapshot.Chunk> chunks = snapshot.chunks();
            ZstdDictionary trainedDict = null;
            ZstdDictCompress fastCompressor = null;
            ZstdDictCompress compactCompressor = null;
            try {
                if (encodeStates && chunks.size() >= 16) {
                    List<byte[]> samples = new ArrayList<>();
                    int sampleTotal = 0;
                    final int maxTotal = 8 * 1024 * 1024;
                    final int maxSingle = 256 * 1024;
                    for (McaSnapshot.Chunk chunk : chunks) {
                        checkCancelled(cancelled);
                        if (sampleTotal >= maxTotal) break;
                        CompoundTag original = readNbt(chunk.payload(), chunk.codec());
                        checkCoordinates(original, snapshot, chunk.slot());
                        byte[] raw = ChunkCodec.serialize(original);
                        int len = Math.min(raw.length, Math.min(maxSingle, maxTotal - sampleTotal));
                        if (len > 0) {
                            samples.add(len == raw.length ? raw : Arrays.copyOf(raw, len));
                            sampleTotal += len;
                        }
                    }
                    trainedDict = ZstdDictionary.train(samples, ZstdDictionary.DEFAULT_DICT_BYTES);
                    if (trainedDict != null) {
                        fastCompressor = trainedDict.newCompressor(ZstdCodec.FAST_LEVEL);
                        compactCompressor = trainedDict.newCompressor(ZstdCodec.COMPACT_LEVEL);
                    }
                }
                try (CompactRegion.PreparedBuilder builder = CompactRegion.createPrepared(target, snapshot.regionX(), snapshot.regionZ())) {
                    builder.setFaultInjector(faults);
                    if (trainedDict != null) {
                        builder.setDictionary(trainedDict.compressed(), CompactRegion.DICT_CODEC_ZSTD);
                    }
                    boolean[] present = new boolean[1024];
                    for (McaSnapshot.Chunk chunk : chunks) {
                        checkCancelled(cancelled);
                        byte[] payload = chunk.payload();
                        int codec = chunk.codec();
                        CompoundTag original = readNbt(payload, codec);
                        checkCoordinates(original, snapshot, chunk.slot());
                        if (encodeStates) {
                            if (original.contains(ChunkCodec.KEY) || original.contains(SectionCodec.KEY)
                                    || original.contains(HeightmapCodec.KEY)) {
                                throw new IOException("Encoded NBT marker reached migration encoder");
                            }
                            ZstdCodec.FastEncodeResult encoded = ZstdCodec.encodeCompact(
                                    original, fastCompressor, compactCompressor);
                            payload = encoded.payload();
                            codec = trainedDict != null ? CompactRegion.CODEC_ZSTD_DICT : CompactRegion.CODEC_ZSTD;
                        }
                        builder.write(chunk.slot(), payload, codec, chunk.timestamp());
                        present[chunk.slot()] = true;
                    }
                    for (int slot = 0; slot < 1024; slot++) {
                        checkCancelled(cancelled);
                        if (!present[slot] && timestamps[slot] != 0) builder.write(slot, null, 0, timestamps[slot]);
                    }
                    checkCancelled(cancelled);
                    builder.finish();
                }
            } finally {
                if (compactCompressor != null) compactCompressor.close();
                if (fastCompressor != null) fastCompressor.close();
                if (trainedDict != null) trainedDict.release();
            }
            checkCancelled(cancelled);
            // 完成持久化后重开验证，每次只解码一个原始块及对应的目标块。
            try (CompactRegion region = CompactRegion.open(target, snapshot.regionX(), snapshot.regionZ(), false)) {
                regionId = region.identity();
                int dictCodec = region.dictionaryCodec();
                byte[] dictionaryBytes = region.dictionary();
                RegionStateDictionary stateDict = dictCodec == CompactRegion.DICT_CODEC_STATES && dictionaryBytes != null
                        ? RegionStateDictionary.fromCompressed(dictionaryBytes) : null;
                try (ZstdDictionary zstdDict = dictCodec == CompactRegion.DICT_CODEC_ZSTD && dictionaryBytes != null
                        ? ZstdDictionary.fromCompressed(dictionaryBytes) : null) {
                    for (McaSnapshot.Chunk chunk : chunks) {
                        checkCancelled(cancelled);
                        CompactRegion.Record stored = region.read(chunk.slot());
                        if (stored == null || !readNbt(chunk.payload(), chunk.codec()).equals(
                                readNbt(stored.payload(), stored.codec(), stateDict, zstdDict))) {
                            throw new IOException("Migrated NBT differs at slot " + chunk.slot());
                        }
                    }
                }
                for (int slot = 0; slot < 1024; slot++) {
                    checkCancelled(cancelled);
                    if (region.timestamp(slot) != timestamps[slot]) throw new IOException("Migrated timestamp differs");
                }
            }
            checkCancelled(cancelled);
            syncDirectory(prepared);
            syncDirectory(directory);
            syncDirectory(directory.getParent());
            return new Prepared(snapshot, directory, regionId,
                    Files.size(target) + Files.size(CompactRegion.ownerPath(target)), transactionId);
        } catch (IOException | RuntimeException | Error failure) {
            try { deletePrepared(directory, snapshot.regionX(), snapshot.regionZ()); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public static PublishResult publish(Prepared prepared, BooleanSupplier cancelled) throws IOException {
        return publish(prepared, cancelled, stage -> {});
    }

    static PublishResult publish(Prepared prepared, BooleanSupplier cancelled, FaultInjector faults) throws IOException {
        McaSnapshot source = prepared.source();
        Path folder = source.folder();
        int x = source.regionX(), z = source.regionZ();
        checkPrepared(prepared);
        Path pending = pendingPath(folder, x, z);
        if (exists(pending)) throw new IOException("Migration recovery required: " + pending);
        if (cancelled.getAsBoolean()) return PublishResult.CANCELLED;
        if (!exists(mcaPath(folder, x, z))) return PublishResult.CHANGED;
        McaSnapshot current = McaSnapshot.capture(folder, x, z);
        if (!Arrays.equals(source.fingerprint(), current.fingerprint())) return PublishResult.CHANGED;
        if (prepared.compactBytes() >= current.sourceBytes()) return PublishResult.NO_GAIN;
        Path target = compactPath(folder, x, z);
        Path staged = compactPath(prepared.directory().resolve("prepared"), x, z);
        requireAbsent(target);
        requireAbsent(CompactRegion.ownerPath(target));
        validateCompact(staged, x, z, prepared.regionId());
        if (Files.size(staged) + Files.size(CompactRegion.ownerPath(staged)) != prepared.compactBytes()) {
            throw new IOException("Prepared size changed");
        }
        Path original = prepared.directory().resolve("original");
        checkPath(original);
        if (exists(original)) {
            try (var files = Files.list(original)) {
                if (files.findAny().isPresent()) throw new IOException("Backup directory is not empty");
            }
        } else Files.createDirectory(original);
        syncDirectory(prepared.directory());
        if (cancelled.getAsBoolean()) return PublishResult.CANCELLED;
        Journal journal = new Journal(1, prepared.transactionId(), prepared.regionId(), null, x, z, source.fingerprint());
        // journal 持久化后才可移动在线文件；Error 留给测试模拟进程突然消失。
        try {
            writeJournal(pending, journal, faults);
            move(mcaPath(folder, x, z), mcaPath(original, x, z));
            faults.after(Stage.MCA_MOVED);
            for (String name : current.externalNames()) move(folder.resolve(name), original.resolve(name));
            move(CompactRegion.ownerPath(staged), CompactRegion.ownerPath(target));
            faults.after(Stage.OWNER_MOVED);
            move(staged, target);
            faults.after(Stage.CQS_MOVED);
            if (recover(folder, x, z, faults) != Recovery.COMMITTED) throw new IOException("Publication did not commit");
            return PublishResult.COMMITTED;
        } catch (IOException | RuntimeException failure) {
            try { recover(folder, x, z); }
            catch (IOException | RuntimeException recovery) { failure.addSuppressed(recovery); }
            throw failure;
        }
    }

    public static PreparedUpgrade prepareUpgrade(CqsSnapshot snapshot, ChunkCodec.Options options,
                                                 BooleanSupplier cancelled) throws IOException {
        return prepareUpgrade(snapshot, options, cancelled, stage -> {});
    }

    static PreparedUpgrade prepareUpgrade(CqsSnapshot snapshot, ChunkCodec.Options options,
                                          BooleanSupplier cancelled,
                                          CompactRegion.BuildFaultInjector faults) throws IOException {
        Objects.requireNonNull(snapshot);
        Objects.requireNonNull(options);
        checkCancelled(cancelled);
        UUID transactionId = UUID.randomUUID();
        Path directory = transactionDirectory(snapshot.folder(), transactionId);
        checkPath(directory);
        Files.createDirectories(directory.getParent());
        Files.createDirectory(directory);
        Path prepared = Files.createDirectory(directory.resolve("prepared"));
        Path target = compactPath(prepared, snapshot.regionX(), snapshot.regionZ());
        try {
            UUID targetRegionId;
            int[] timestamps = snapshot.timestamps();
            List<CqsSnapshot.Chunk> chunks = snapshot.chunks();
            int srcDictCodec = snapshot.dictionaryCodec();
            byte[] srcDictBytes = snapshot.dictionary();
            RegionStateDictionary srcStateDict = srcDictCodec == CompactRegion.DICT_CODEC_STATES && srcDictBytes != null
                    ? RegionStateDictionary.fromCompressed(srcDictBytes) : null;
            ZstdDictionary trainedDict = null;
            ZstdDictionary activeDict = null;
            ZstdDictCompress fastCompressor = null;
            ZstdDictCompress compactCompressor = null;
            boolean dictTrained = false;
            boolean anyCodecUpgraded = false;
            try (ZstdDictionary srcZstdDict = srcDictCodec == CompactRegion.DICT_CODEC_ZSTD && srcDictBytes != null
                    ? ZstdDictionary.fromCompressed(srcDictBytes) : null) {
                try {
                    if (srcZstdDict != null) {
                        activeDict = srcZstdDict;
                        fastCompressor = activeDict.newCompressor(ZstdCodec.FAST_LEVEL);
                        compactCompressor = activeDict.newCompressor(ZstdCodec.COMPACT_LEVEL);
                    } else if (chunks.size() >= CqsSnapshot.ZSTD_DICT_MIN_CHUNKS) {
                        List<byte[]> samples = new ArrayList<>();
                        int sampleTotal = 0;
                        final int maxTotal = 8 * 1024 * 1024;
                        final int maxSingle = 256 * 1024;
                        for (CqsSnapshot.Chunk chunk : chunks) {
                            checkCancelled(cancelled);
                            if (sampleTotal >= maxTotal) break;
                            CompoundTag original = readNbtForUpgrade(chunk.payload(), chunk.codec(), srcStateDict, srcZstdDict);
                            if (original == null) continue;
                            checkCoordinates(original, snapshot.regionX(), snapshot.regionZ(), chunk.slot());
                            byte[] raw = ChunkCodec.serialize(original);
                            int len = Math.min(raw.length, Math.min(maxSingle, maxTotal - sampleTotal));
                            if (len > 0) {
                                samples.add(len == raw.length ? raw : Arrays.copyOf(raw, len));
                                sampleTotal += len;
                            }
                        }
                        trainedDict = ZstdDictionary.train(samples, ZstdDictionary.DEFAULT_DICT_BYTES);
                        if (trainedDict != null) {
                            dictTrained = true;
                            activeDict = trainedDict;
                            fastCompressor = activeDict.newCompressor(ZstdCodec.FAST_LEVEL);
                            compactCompressor = activeDict.newCompressor(ZstdCodec.COMPACT_LEVEL);
                        }
                    }
                    try (CompactRegion.PreparedBuilder builder = CompactRegion.createPrepared(
                            target, snapshot.regionX(), snapshot.regionZ())) {
                        builder.setFaultInjector(faults);
                        if (activeDict != null) {
                            builder.setDictionary(activeDict.compressed(), CompactRegion.DICT_CODEC_ZSTD);
                        }
                        boolean[] present = new boolean[1024];
                        for (CqsSnapshot.Chunk chunk : chunks) {
                            checkCancelled(cancelled);
                            CompoundTag original = readNbtForUpgrade(chunk.payload(), chunk.codec(), srcStateDict, srcZstdDict);
                            byte[] outPayload;
                            int outCodec;
                            if (original == null) {
                                // 超过 64 MiB 后台预算的合法原版大块原样保留，不入字典且不触发无意义重编码。
                                outPayload = chunk.payload();
                                outCodec = chunk.codec();
                            } else {
                                checkCoordinates(original, snapshot.regionX(), snapshot.regionZ(), chunk.slot());
                                ZstdCodec.FastEncodeResult encoded = ZstdCodec.encodeCompact(
                                        original, fastCompressor, compactCompressor);
                                outPayload = encoded.payload();
                                outCodec = activeDict != null ? CompactRegion.CODEC_ZSTD_DICT : CompactRegion.CODEC_ZSTD;
                                if (outCodec != chunk.codec()) anyCodecUpgraded = true;
                            }
                            builder.write(chunk.slot(), outPayload, outCodec, chunk.timestamp());
                            present[chunk.slot()] = true;
                        }
                        for (int slot = 0; slot < 1024; slot++) {
                            checkCancelled(cancelled);
                            if (!present[slot] && timestamps[slot] != 0) builder.write(slot, null, 0, timestamps[slot]);
                        }
                        checkCancelled(cancelled);
                        builder.finish();
                    }
                } finally {
                    if (compactCompressor != null) compactCompressor.close();
                    if (fastCompressor != null) fastCompressor.close();
                    if (trainedDict != null) trainedDict.release();
                }
                checkCancelled(cancelled);
                try (CompactRegion region = CompactRegion.open(target, snapshot.regionX(), snapshot.regionZ(), false)) {
                    targetRegionId = region.identity();
                    if (targetRegionId.equals(snapshot.regionId())) {
                        throw new IOException("Upgrade target UUID must differ from source UUID");
                    }
                    int dstDictCodec = region.dictionaryCodec();
                    byte[] dstDictBytes = region.dictionary();
                    try (ZstdDictionary dstZstdDict = dstDictCodec == CompactRegion.DICT_CODEC_ZSTD && dstDictBytes != null
                            ? ZstdDictionary.fromCompressed(dstDictBytes) : null) {
                        for (CqsSnapshot.Chunk chunk : chunks) {
                            checkCancelled(cancelled);
                            CompactRegion.Record stored = region.read(chunk.slot());
                            if (stored == null) {
                                throw new IOException("Upgraded chunk missing at slot " + chunk.slot());
                            }
                            CompoundTag expected = readNbtUnbounded(chunk.payload(), chunk.codec(), srcStateDict, srcZstdDict);
                            CompoundTag actual = readNbtUnbounded(stored.payload(), stored.codec(), null, dstZstdDict);
                            if (!expected.equals(actual)) {
                                throw new IOException("Upgraded NBT differs at slot " + chunk.slot());
                            }
                        }
                    }
                    for (int slot = 0; slot < 1024; slot++) {
                        checkCancelled(cancelled);
                        if (region.timestamp(slot) != timestamps[slot]) {
                            throw new IOException("Upgraded timestamp differs at slot " + slot);
                        }
                    }
                }
            }
            checkCancelled(cancelled);
            syncDirectory(prepared);
            syncDirectory(directory);
            syncDirectory(directory.getParent());
            return new PreparedUpgrade(snapshot, directory, targetRegionId,
                    Files.size(target) + Files.size(CompactRegion.ownerPath(target)), transactionId,
                    dictTrained, anyCodecUpgraded, snapshot.requiresFormatUpgrade());
        } catch (IOException | RuntimeException | Error failure) {
            try { deletePrepared(directory, snapshot.regionX(), snapshot.regionZ()); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public static PublishResult publishUpgrade(PreparedUpgrade prepared, BooleanSupplier cancelled) throws IOException {
        return publishUpgrade(prepared, cancelled, stage -> {});
    }

    static PublishResult publishUpgrade(PreparedUpgrade prepared, BooleanSupplier cancelled,
                                        UpgradeFaultInjector faults) throws IOException {
        CqsSnapshot source = prepared.source();
        Path folder = source.folder();
        int x = source.regionX(), z = source.regionZ();
        checkPreparedUpgrade(prepared);
        Path pending = pendingPath(folder, x, z);
        if (exists(pending)) throw new IOException("Migration recovery required: " + pending);
        if (cancelled.getAsBoolean()) return PublishResult.CANCELLED;
        Path liveCqs = compactPath(folder, x, z);
        Path liveOwner = CompactRegion.ownerPath(liveCqs);
        if (!exists(liveCqs) || !exists(liveOwner)) return PublishResult.CHANGED;
        if (exists(mcaPath(folder, x, z))) throw new IOException("Ambiguous MCA and compact region: " + liveCqs);
        CqsSnapshot current = CqsSnapshot.capture(folder, x, z);
        if (!Arrays.equals(source.fingerprint(), current.fingerprint())
                || !source.regionId().equals(current.regionId())) {
            return PublishResult.CHANGED;
        }
        boolean containerOrDictUpgraded = source.version() < CompactRegion.LATEST_VERSION
                || source.dictionaryCodec() == CompactRegion.DICT_CODEC_STATES
                || prepared.dictTrained();
        if (!containerOrDictUpgraded && !prepared.anyCodecUpgraded()) {
            if (source.upgradeKind() == CqsSnapshot.UpgradeKind.FORMAT_UPGRADE) {
                return PublishResult.UP_TO_DATE;
            }
            if (prepared.compactBytes() >= current.sourceBytes()) {
                return PublishResult.NO_GAIN;
            }
        }
        if (prepared.targetRegionId().equals(source.regionId())) {
            throw new IOException("Upgrade target UUID must differ from source UUID");
        }
        Path staged = compactPath(prepared.directory().resolve("prepared"), x, z);
        Path stagedOwner = CompactRegion.ownerPath(staged);
        validateCompact(staged, x, z, prepared.targetRegionId());
        if (Files.size(staged) + Files.size(stagedOwner) != prepared.compactBytes()) {
            throw new IOException("Prepared upgrade size changed");
        }
        Path original = prepared.directory().resolve("original");
        checkPath(original);
        if (exists(original)) {
            try (var files = Files.list(original)) {
                if (files.findAny().isPresent()) throw new IOException("Backup directory is not empty");
            }
        } else Files.createDirectory(original);
        syncDirectory(prepared.directory());
        if (cancelled.getAsBoolean()) return PublishResult.CANCELLED;
        Journal journal = new Journal(2, prepared.transactionId(), prepared.targetRegionId(),
                source.regionId(), x, z, source.fingerprint());
        try {
            writeJournalV2(pending, journal, faults);
            move(liveCqs, compactPath(original, x, z));
            faults.after(UpgradeStage.SOURCE_CQS_MOVED);
            move(liveOwner, CompactRegion.ownerPath(compactPath(original, x, z)));
            faults.after(UpgradeStage.SOURCE_OWNER_MOVED);
            move(stagedOwner, liveOwner);
            faults.after(UpgradeStage.TARGET_OWNER_MOVED);
            move(staged, liveCqs);
            faults.after(UpgradeStage.TARGET_CQS_MOVED);
            if (recoverUpgrade(folder, x, z, journal, faults) != Recovery.COMMITTED) {
                throw new IOException("Upgrade publication did not commit");
            }
            return PublishResult.COMMITTED;
        } catch (IOException | RuntimeException failure) {
            try { recover(folder, x, z); }
            catch (IOException | RuntimeException recovery) { failure.addSuppressed(recovery); }
            throw failure;
        }
    }

    public static void discardUpgrade(PreparedUpgrade prepared) throws IOException {
        checkPreparedUpgrade(prepared);
        Path pending = pendingPath(prepared.source().folder(), prepared.source().regionX(), prepared.source().regionZ());
        if (exists(pending)) throw new IOException("Cannot discard while recovery is pending");
        deletePrepared(prepared.directory(), prepared.source().regionX(), prepared.source().regionZ());
    }

    private static void checkPreparedUpgrade(PreparedUpgrade prepared) throws IOException {
        Path expected = transactionDirectory(prepared.source().folder(), prepared.transactionId());
        if (!expected.equals(prepared.directory().toAbsolutePath().normalize())) throw new IOException("Invalid transaction directory");
        checkPath(expected);
    }

    public static Path pendingPath(Path folder, int rx, int rz) {
        return folder.resolve("r." + rx + "." + rz + ".cqs.migrating");
    }

    public static Recovery recover(Path folder, int rx, int rz) throws IOException {
        return recover(folder, rx, rz, stage -> {});
    }

    private static Recovery recover(Path folder, int rx, int rz, FaultInjector faults) throws IOException {
        folder = folder.toAbsolutePath().normalize();
        checkPath(folder);
        Path pending = pendingPath(folder, rx, rz);
        if (!exists(pending)) return Recovery.NONE;
        Journal journal = readJournal(pending, rx, rz);
        if (journal.version() == 2) {
            return recoverUpgrade(folder, rx, rz, journal, stage -> {
                if (stage == UpgradeStage.ORIGINAL_DELETED) faults.after(Stage.ORIGINAL_DELETED);
                else if (stage == UpgradeStage.ORIGINALS_REMOVED) faults.after(Stage.ORIGINALS_REMOVED);
            });
        }
        Path directory = transactionDirectory(folder, journal.transactionId());
        Path original = directory.resolve("original");
        Path staged = compactPath(directory.resolve("prepared"), rx, rz);
        Path target = compactPath(folder, rx, rz);
        Path source = mcaPath(folder, rx, rz);
        Path backup = mcaPath(original, rx, rz);
        checkPath(directory);
        checkPath(original);
        checkPath(staged);
        if (exists(target)) {
            requireAbsent(source);
            validateCompact(target, rx, rz, journal.regionId());
            // CQS 发布后不再回退原件；删除中断可依据日志与 CQS 身份继续清理。
            deleteOriginals(original, folder, rx, rz, faults);
            faults.after(Stage.ORIGINALS_REMOVED);
            removeJournal(pending, journal);
            deletePrepared(directory, rx, rz);
            return Recovery.COMMITTED;
        }
        if (exists(source) && exists(backup)) throw new IOException("MCA source/backup conflict");
        Path available = exists(backup) ? original : folder;
        McaSnapshot saved = McaSnapshot.capture(available, rx, rz, available.equals(original) ? folder : original);
        verifyFingerprint(saved, journal);
        Path owner = CompactRegion.ownerPath(target);
        if (exists(owner)) {
            validateOwner(owner, journal);
            requireAbsent(CompactRegion.ownerPath(staged));
        }
        // 全部冲突检查在恢复移动之前完成；恢复本身再次中断也可从混合位置继续。
        for (String name : saved.externalNames()) {
            if (exists(folder.resolve(name)) && exists(original.resolve(name))) {
                throw new IOException("External source/backup conflict: " + name);
            }
        }
        if (exists(owner)) move(owner, CompactRegion.ownerPath(staged));
        for (String name : saved.externalNames()) {
            if (exists(original.resolve(name))) move(original.resolve(name), folder.resolve(name));
        }
        if (exists(backup)) move(backup, source);
        verifyFingerprint(McaSnapshot.capture(folder, rx, rz), journal);
        removeJournal(pending, journal);
        return Recovery.ROLLED_BACK;
    }

    private static Recovery recoverUpgrade(Path folder, int rx, int rz, Journal journal,
                                           UpgradeFaultInjector faults) throws IOException {
        if (journal.sourceRegionId() == null || journal.sourceRegionId().equals(journal.targetRegionId())) {
            throw new IOException("Invalid upgrade journal UUID pair");
        }
        Path pending = pendingPath(folder, rx, rz);
        Path directory = transactionDirectory(folder, journal.transactionId());
        Path original = directory.resolve("original");
        Path staged = compactPath(directory.resolve("prepared"), rx, rz);
        Path stagedOwner = CompactRegion.ownerPath(staged);
        Path liveCqs = compactPath(folder, rx, rz);
        Path liveOwner = CompactRegion.ownerPath(liveCqs);
        Path backupCqs = compactPath(original, rx, rz);
        Path backupOwner = CompactRegion.ownerPath(backupCqs);
        checkPath(directory);
        checkPath(original);
        checkPath(staged);
        requireAbsent(mcaPath(folder, rx, rz));

        UUID liveCqsId = exists(liveCqs) ? CqsSnapshot.readIdentityUuid(liveCqs, HEADER_MAGIC, rx, rz, true) : null;
        if (journal.targetRegionId().equals(liveCqsId)) {
            validateCompact(liveCqs, rx, rz, journal.targetRegionId());
            deleteUpgradeOriginals(original, rx, rz, journal.sourceRegionId(), faults);
            faults.after(UpgradeStage.ORIGINALS_REMOVED);
            removeJournal(pending, journal);
            deletePrepared(directory, rx, rz);
            return Recovery.COMMITTED;
        }
        if (liveCqsId != null && !journal.sourceRegionId().equals(liveCqsId)) {
            throw new IOException("Unexpected live compact region UUID during upgrade recovery");
        }

        UUID liveOwnerId = exists(liveOwner) ? CqsSnapshot.readIdentityUuid(liveOwner, OWNER_MAGIC, rx, rz, false) : null;
        boolean hasBackupCqs = exists(backupCqs);
        boolean hasBackupOwner = exists(backupOwner);
        if (liveOwnerId != null) {
            if (journal.targetRegionId().equals(liveOwnerId)) {
                if (liveCqsId != null || exists(stagedOwner) || !hasBackupCqs || !hasBackupOwner) {
                    throw new IOException("Conflicting files during upgrade rollback");
                }
            } else if (journal.sourceRegionId().equals(liveOwnerId)) {
                if (hasBackupOwner || (liveCqsId != null) == hasBackupCqs) {
                    throw new IOException("Conflicting source/backup files during upgrade rollback");
                }
            } else {
                throw new IOException("Unexpected live owner UUID during upgrade recovery");
            }
        } else {
            if (liveCqsId != null || !hasBackupCqs || !hasBackupOwner) {
                throw new IOException("Missing compact backup files during upgrade rollback");
            }
        }
        Path checkCqs = hasBackupCqs ? backupCqs : liveCqs;
        Path checkOwner = hasBackupOwner ? backupOwner : liveOwner;
        if (!Arrays.equals(CqsSnapshot.fingerprint(checkCqs, checkOwner), journal.fingerprint())) {
            throw new IOException("Original compact fingerprint mismatch during upgrade rollback");
        }

        if (journal.targetRegionId().equals(liveOwnerId)) {
            move(liveOwner, stagedOwner);
        }
        if (hasBackupOwner) move(backupOwner, liveOwner);
        if (hasBackupCqs) move(backupCqs, liveCqs);
        if (!Arrays.equals(CqsSnapshot.fingerprint(liveCqs, liveOwner), journal.fingerprint())) {
            throw new IOException("Restored compact fingerprint mismatch after upgrade rollback");
        }
        validateCompact(liveCqs, rx, rz, journal.sourceRegionId());
        removeJournal(pending, journal);
        return Recovery.ROLLED_BACK;
    }

    private static void deleteUpgradeOriginals(Path original, int x, int z, UUID sourceId,
                                               UpgradeFaultInjector faults) throws IOException {
        if (!exists(original)) return;
        Path expectedCqs = compactPath(original, x, z);
        Path expectedOwner = CompactRegion.ownerPath(expectedCqs);
        Set<String> allowed = Set.of(expectedCqs.getFileName().toString(), expectedOwner.getFileName().toString());
        List<Path> files;
        try (var entries = Files.list(original)) { files = entries.sorted().toList(); }
        // 先校验整份清单及 UUID，绝不误删非旧源备份文件。
        for (Path file : files) {
            String name = file.getFileName().toString();
            if (!allowed.contains(name)) throw new IOException("Unexpected upgrade backup file: " + file);
            requireFile(file);
            boolean header = file.equals(expectedCqs);
            UUID id = CqsSnapshot.readIdentityUuid(file, header ? HEADER_MAGIC : OWNER_MAGIC, x, z, header);
            if (!sourceId.equals(id)) throw new IOException("Upgrade backup UUID mismatch: " + file);
        }
        for (Path file : files) {
            Files.delete(file);
            faults.after(UpgradeStage.ORIGINAL_DELETED);
        }
        syncDirectory(original);
    }

    private static void deleteOriginals(Path original, Path folder, int x, int z, FaultInjector faults) throws IOException {
        if (!exists(original)) return;
        Set<String> allowed = new HashSet<>();
        allowed.add(mcaPath(original, x, z).getFileName().toString());
        for (int slot = 0; slot < 1024; slot++) {
            allowed.add("c." + ((long) x * 32 + (slot & 31)) + "." + ((long) z * 32 + (slot >>> 5)) + ".mcc");
        }
        List<Path> files;
        try (var entries = Files.list(original)) { files = entries.sorted().toList(); }
        // 先检查整份清单；不递归删除目录，不触碰未知文件或其他事务。
        for (Path file : files) {
            if (!allowed.contains(file.getFileName().toString())) throw new IOException("Unexpected transaction original: " + file);
            requireFile(file);
            requireAbsent(folder.resolve(file.getFileName()));
        }
        for (Path file : files) {
            Files.delete(file);
            faults.after(Stage.ORIGINAL_DELETED);
        }
        syncDirectory(original);
    }

    public static void discard(Prepared prepared) throws IOException {
        checkPrepared(prepared);
        Path pending = pendingPath(prepared.source().folder(), prepared.source().regionX(), prepared.source().regionZ());
        if (exists(pending)) throw new IOException("Cannot discard while recovery is pending");
        deletePrepared(prepared.directory(), prepared.source().regionX(), prepared.source().regionZ());
    }

    private static void deletePrepared(Path directory, int x, int z) throws IOException {
        checkPath(directory);
        Path staged = compactPath(directory.resolve("prepared"), x, z);
        for (Path file : List.of(staged, CompactRegion.ownerPath(staged), directory.resolve("journal.tmp"))) {
            if (exists(file)) { requireFile(file); Files.delete(file); }
        }
        deleteEmpty(directory.resolve("prepared"));
        deleteEmpty(directory.resolve("original"));
        deleteEmpty(directory);
    }

    private static void deleteEmpty(Path directory) throws IOException {
        checkPath(directory);
        if (!exists(directory)) return;
        try { Files.delete(directory); }
        catch (DirectoryNotEmptyException retained) { /* 原件和未知文件必须保留。 */ }
    }

    private static void checkPrepared(Prepared prepared) throws IOException {
        Path expected = transactionDirectory(prepared.source().folder(), prepared.transactionId());
        if (!expected.equals(prepared.directory().toAbsolutePath().normalize())) throw new IOException("Invalid transaction directory");
        checkPath(expected);
    }
    private static Path transactionDirectory(Path folder, UUID id) {
        return folder.toAbsolutePath().normalize().resolve(".chunksqueeze-migration").resolve(id.toString());
    }
    private static Path compactPath(Path folder, int x, int z) { return folder.resolve("r." + x + "." + z + ".cqs"); }
    private static Path mcaPath(Path folder, int x, int z) { return folder.resolve("r." + x + "." + z + ".mca"); }
    private static void checkCancelled(BooleanSupplier cancelled) throws Cancelled {
        if (cancelled.getAsBoolean()) throw new Cancelled();
    }
    private static void requireAbsent(Path path) throws IOException {
        checkPath(path);
        if (exists(path)) throw new FileAlreadyExistsException(path.toString());
    }
    private static void move(Path source, Path target) throws IOException {
        requireFile(source);
        requireAbsent(target);
        // 调用者持有独占门；ATOMIC_MOVE 在部分系统忽略“不替换”，所以必须先检查目标。
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        syncDirectory(target.getParent());
        if (!source.getParent().equals(target.getParent())) syncDirectory(source.getParent());
    }
    private static void syncDirectory(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (AccessDeniedException unsupportedOnWindows) {
            // Windows 默认 provider 不提供目录句柄；文件 force 与原子移动仍为必需。
            if (!System.getProperty("os.name", "").startsWith("Windows")) throw unsupportedOnWindows;
        }
    }
    private static void verifyFingerprint(McaSnapshot snapshot, Journal journal) throws IOException {
        if (!Arrays.equals(snapshot.fingerprint(), journal.fingerprint())) throw new IOException("Original fingerprint mismatch");
    }
    private static void validateCompact(Path path, int x, int z, UUID id) throws IOException {
        requireFile(path);
        requireFile(CompactRegion.ownerPath(path));
        try (CompactRegion region = CompactRegion.open(path, x, z, false)) {
            if (!region.identity().equals(id)) throw new IOException("Unexpected compact UUID");
            int dictCodec = region.dictionaryCodec();
            byte[] bytes = region.dictionary();
            RegionStateDictionary stateDict = dictCodec == CompactRegion.DICT_CODEC_STATES && bytes != null
                    ? RegionStateDictionary.fromCompressed(bytes) : null;
            try (ZstdDictionary zstdDict = dictCodec == CompactRegion.DICT_CODEC_ZSTD && bytes != null
                    ? ZstdDictionary.fromCompressed(bytes) : null) {
                for (int slot = 0; slot < 1024; slot++) {
                    CompactRegion.Record record = region.read(slot);
                    if (record != null && record.codec() >= 4) {
                        readNbt(record.payload(), record.codec(), stateDict, zstdDict);
                    }
                }
            }
        }
    }
    private static void validateOwner(Path path, Journal journal) throws IOException {
        requireFile(path);
        if (Files.size(path) != 512) throw new IOException("Invalid owner length");
        byte[] bytes = Files.readAllBytes(path);
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, 40);
        crc.update(bytes, 44, 468);
        ByteBuffer input = ByteBuffer.wrap(bytes);
        byte[] magic = new byte[8]; input.get(magic);
        if (!Arrays.equals(magic, "CSQOWN01".getBytes(StandardCharsets.US_ASCII))
                || input.getInt() != 1 || input.getInt() != journal.x() || input.getInt() != journal.z()
                || input.getInt() != 512 || !new UUID(input.getLong(), input.getLong()).equals(journal.regionId())
                || input.getInt() != (int) crc.getValue()) throw new IOException("Invalid published owner identity");
        while (input.hasRemaining()) if (input.get() != 0) throw new IOException("Invalid owner reserved bytes");
    }
    private static void writeJournal(Path path, Journal journal, FaultInjector faults) throws IOException {
        requireAbsent(path);
        Path temporary = transactionDirectory(path.getParent(), journal.transactionId()).resolve("journal.tmp");
        requireAbsent(temporary);
        ByteBuffer bytes = ByteBuffer.allocate(JOURNAL_V1_BYTES);
        bytes.put(MAGIC).putInt(1);
        putUuid(bytes, journal.transactionId());
        putUuid(bytes, journal.targetRegionId());
        bytes.putInt(journal.x()).putInt(journal.z()).put(journal.fingerprint());
        CRC32 crc = new CRC32(); crc.update(bytes.array(), 0, JOURNAL_V1_BYTES - 4);
        bytes.putInt((int) crc.getValue()).flip();
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            faults.after(Stage.JOURNAL_CREATED);
            while (bytes.hasRemaining()) if (channel.write(bytes) <= 0) throw new IOException("Journal write made no progress");
            channel.force(true);
        }
        faults.after(Stage.JOURNAL_FORCED);
        move(temporary, path);
        faults.after(Stage.JOURNAL_PUBLISHED);
    }
    private static void writeJournalV2(Path path, Journal journal, UpgradeFaultInjector faults) throws IOException {
        if (journal.sourceRegionId() == null || journal.targetRegionId().equals(journal.sourceRegionId())) {
            throw new IOException("Upgrade journal source and target UUID must differ");
        }
        requireAbsent(path);
        Path temporary = transactionDirectory(path.getParent(), journal.transactionId()).resolve("journal.tmp");
        requireAbsent(temporary);
        ByteBuffer bytes = ByteBuffer.allocate(JOURNAL_V2_BYTES);
        bytes.put(MAGIC).putInt(2);
        putUuid(bytes, journal.transactionId());
        putUuid(bytes, journal.targetRegionId());
        putUuid(bytes, journal.sourceRegionId());
        bytes.putInt(journal.x()).putInt(journal.z()).put(journal.fingerprint());
        CRC32 crc = new CRC32(); crc.update(bytes.array(), 0, JOURNAL_V2_BYTES - 4);
        bytes.putInt((int) crc.getValue()).flip();
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            faults.after(UpgradeStage.JOURNAL_CREATED);
            while (bytes.hasRemaining()) if (channel.write(bytes) <= 0) throw new IOException("Journal write made no progress");
            channel.force(true);
        }
        faults.after(UpgradeStage.JOURNAL_FORCED);
        move(temporary, path);
        faults.after(UpgradeStage.JOURNAL_PUBLISHED);
    }
    private static Journal readJournal(Path path, int x, int z) throws IOException {
        requireFile(path);
        long size = Files.size(path);
        if (size != JOURNAL_V1_BYTES && size != JOURNAL_V2_BYTES) {
            throw new IOException("Invalid migration journal length");
        }
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length != size) throw new IOException("Journal changed during read");
        ByteBuffer input = ByteBuffer.wrap(bytes);
        byte[] magic = new byte[8]; input.get(magic);
        int version = input.getInt();
        if (!Arrays.equals(magic, MAGIC) || (version == 1 && bytes.length != JOURNAL_V1_BYTES)
                || (version == 2 && bytes.length != JOURNAL_V2_BYTES) || (version != 1 && version != 2)) {
            throw new IOException("Unsupported migration journal");
        }
        UUID transactionId = getUuid(input), targetRegionId = getUuid(input);
        UUID sourceRegionId = version == 2 ? getUuid(input) : null;
        if (version == 2 && targetRegionId.equals(sourceRegionId)) {
            throw new IOException("Upgrade journal source and target UUID must differ");
        }
        if (input.getInt() != x || input.getInt() != z) throw new IOException("Migration journal coordinates mismatch");
        byte[] fingerprint = new byte[32]; input.get(fingerprint);
        CRC32 crc = new CRC32(); crc.update(bytes, 0, bytes.length - 4);
        if (input.getInt() != (int) crc.getValue()) throw new IOException("Migration journal CRC mismatch");
        return new Journal(version, transactionId, targetRegionId, sourceRegionId, x, z, fingerprint);
    }
    private static void putUuid(ByteBuffer bytes, UUID id) { bytes.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()); }
    private static UUID getUuid(ByteBuffer bytes) { return new UUID(bytes.getLong(), bytes.getLong()); }
    private static void removeJournal(Path path, Journal journal) throws IOException {
        Files.delete(path);
        try {
            syncDirectory(path.getParent());
        } catch (IOException failure) {
            // 删除的持久化失败时，仍通过完整临时文件恢复故障标记。
            try {
                if (journal.version() == 2) writeJournalV2(path, journal, stage -> {});
                else writeJournal(path, journal, stage -> {});
            } catch (IOException restore) { failure.addSuppressed(restore); }
            throw failure;
        }
    }
    private static CompoundTag readNbt(byte[] payload, int codec) throws IOException {
        return readNbt(payload, codec, null, null);
    }
    public static CompoundTag readNbt(byte[] payload, int codec, RegionStateDictionary dictionary) throws IOException {
        return readNbt(payload, codec, dictionary, null);
    }
    public static CompoundTag readNbt(byte[] payload, int codec, RegionStateDictionary dictionary,
                                      ZstdDictionary zstdDictionary) throws IOException {
        CompoundTag tag;
        if (codec == CompactRegion.CODEC_ZSTD) {
            tag = ZstdCodec.readNbt(payload, null, 64 * 1024 * 1024);
        } else if (codec == CompactRegion.CODEC_ZSTD_DICT) {
            if (zstdDictionary == null) throw new IOException("Missing Zstd dictionary for codec 7 record");
            tag = ZstdCodec.readNbt(payload, zstdDictionary, 64 * 1024 * 1024);
        } else {
            InputStream raw = new ByteArrayInputStream(payload);
            InputStream decoded = switch (codec) {
                case 1 -> new GZIPInputStream(raw);
                case 2, 4, 5 -> new InflaterInputStream(raw);
                case 3 -> raw;
                default -> throw new IOException("Unsupported NBT codec");
            };
            try (var input = new DataInputStream(new net.minecraft.util.FastBufferedInputStream(decoded))) {
                tag = NbtIo.read(input, NbtAccounter.create(64L * 1024 * 1024));
                if (input.read() != -1) throw new IOException("Trailing NBT data");
            } catch (NbtAccounterException malformed) {
                throw new IOException("NBT exceeds migration quota", malformed);
            }
        }
        boolean hasChunk = tag.contains(ChunkCodec.KEY);
        boolean hasSection = tag.contains(SectionCodec.KEY);
        boolean shared = tag.contains(ChunkCodec.KEY, Tag.TAG_COMPOUND)
                && tag.getCompound(ChunkCodec.KEY).getInt("version") == 2;
        if ((codec == 5) != hasSection
                || codec == 4 && !shared || codec < 4 && shared) {
            throw new IOException("Shared NBT marker and record codec disagree");
        }
        if ((codec == CompactRegion.CODEC_ZSTD || codec == CompactRegion.CODEC_ZSTD_DICT) && (hasChunk || hasSection)) {
            throw new IOException("Zstd chunk record must not contain legacy state/section markers");
        }
        CompoundTag decoded = (codec == 4 || codec == 5)
                ? SectionCodec.decodeInPlace(tag, dictionary)
                : hasChunk ? ChunkCodec.decodeInPlace(tag, null) : tag;
        return HeightmapCodec.decodeInPlace(decoded);
    }
    private static CompoundTag readNbtForUpgrade(byte[] payload, int codec,
                                                 RegionStateDictionary dictionary,
                                                 ZstdDictionary zstdDictionary) throws IOException {
        if (codec == CompactRegion.CODEC_ZSTD) {
            long contentSize = ZstdCodec.frameContentSize(payload);
            if (contentSize > ChunkCodec.MAX_BYTES) {
                CompoundTag probe = readNbtUnbounded(payload, codec, dictionary, zstdDictionary);
                if (!probe.contains(ChunkCodec.KEY) && !probe.contains(SectionCodec.KEY)
                        && !probe.contains(HeightmapCodec.KEY)) {
                    return null;
                }
                throw new IOException("Oversized marked Zstd chunk record");
            }
        }
        try {
            return readNbt(payload, codec, dictionary, zstdDictionary);
        } catch (IOException oversized) {
            // 仅对无 marker 且确属超 64 MiB 的合法原版 NBT 返回 null 保留原样。
            if (codec <= 3) {
                CompoundTag probe = readNbtUnbounded(payload, codec, dictionary, zstdDictionary);
                if (!probe.contains(ChunkCodec.KEY) && !probe.contains(SectionCodec.KEY)
                        && !probe.contains(HeightmapCodec.KEY)) {
                    return null;
                }
            }
            throw oversized;
        }
    }
    private static CompoundTag readNbtUnbounded(byte[] payload, int codec,
                                                RegionStateDictionary dictionary,
                                                ZstdDictionary zstdDictionary) throws IOException {
        CompoundTag tag;
        if (codec == CompactRegion.CODEC_ZSTD) {
            tag = ZstdCodec.readNbt(payload, null, Integer.MAX_VALUE - 8);
        } else if (codec == CompactRegion.CODEC_ZSTD_DICT) {
            if (zstdDictionary == null) throw new IOException("Missing Zstd dictionary for codec 7 record");
            tag = ZstdCodec.readNbt(payload, zstdDictionary, Integer.MAX_VALUE - 8);
        } else {
            InputStream raw = new ByteArrayInputStream(payload);
            InputStream decoded = switch (codec) {
                case 1 -> new GZIPInputStream(raw);
                case 2, 4, 5 -> new InflaterInputStream(raw);
                case 3 -> raw;
                default -> throw new IOException("Unsupported NBT codec");
            };
            try (var input = new DataInputStream(new net.minecraft.util.FastBufferedInputStream(decoded))) {
                tag = NbtIo.read(input, NbtAccounter.unlimitedHeap());
                if (input.read() != -1) throw new IOException("Trailing NBT data");
            }
        }
        boolean hasChunk = tag.contains(ChunkCodec.KEY);
        boolean hasSection = tag.contains(SectionCodec.KEY);
        boolean shared = tag.contains(ChunkCodec.KEY, Tag.TAG_COMPOUND)
                && tag.getCompound(ChunkCodec.KEY).getInt("version") == 2;
        if ((codec == 5) != hasSection
                || codec == 4 && !shared || codec != 5 && codec < 4 && shared) {
            throw new IOException("Shared NBT marker and record codec disagree");
        }
        if ((codec == CompactRegion.CODEC_ZSTD || codec == CompactRegion.CODEC_ZSTD_DICT) && (hasChunk || hasSection)) {
            throw new IOException("Zstd chunk record must not contain legacy state/section markers");
        }
        CompoundTag decoded = (codec == 4 || codec == 5)
                ? SectionCodec.decodeInPlace(tag, dictionary)
                : hasChunk ? ChunkCodec.decodeInPlace(tag, null) : tag;
        return HeightmapCodec.decodeInPlace(decoded);
    }
    private static void checkCoordinates(CompoundTag tag, McaSnapshot snapshot, int slot) throws IOException {
        checkCoordinates(tag, snapshot.regionX(), snapshot.regionZ(), slot);
    }
    private static void checkCoordinates(CompoundTag tag, int regionX, int regionZ, int slot) throws IOException {
        if ((tag.contains("xPos") && (!tag.contains("xPos", Tag.TAG_INT)
                || tag.getInt("xPos") != regionX * 32 + (slot & 31)))
                || (tag.contains("zPos") && (!tag.contains("zPos", Tag.TAG_INT)
                || tag.getInt("zPos") != regionZ * 32 + (slot >>> 5)))) {
            throw new IOException("Chunk coordinates disagree with canonical slot");
        }
    }
}
