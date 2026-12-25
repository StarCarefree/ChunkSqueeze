package cn.star.chunksqueeze.migration;

import cn.star.chunksqueeze.codec.ChunkCodec;
import cn.star.chunksqueeze.codec.IndexCodec;
import cn.star.chunksqueeze.codec.RegionStateDictionary;
import cn.star.chunksqueeze.codec.SectionCodec;
import cn.star.chunksqueeze.codec.ZstdCodec;
import cn.star.chunksqueeze.codec.ZstdDictionary;
import cn.star.chunksqueeze.storage.CompactRegion;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

import static cn.star.chunksqueeze.migration.MigrationTransaction.*;
import static org.junit.jupiter.api.Assertions.*;

class UpgradeTransactionTest {
    @TempDir Path tempDir;
    private static final ChunkCodec.Options OPTIONS = new ChunkCodec.Options(0, false);
    private static final class PowerLoss extends Error {}

    private static CompoundTag chunk(int x, int z) {
        CompoundTag root = new CompoundTag();
        root.putString("Status", "minecraft:full");
        root.putInt("DataVersion", 3955);
        root.putInt("xPos", x);
        root.putInt("zPos", z);
        ListTag sections = new ListTag();
        for (int y = -4; y < 8; y++) {
            CompoundTag section = new CompoundTag();
            CompoundTag states = new CompoundTag();
            section.putByte("Y", (byte) y);
            section.putByteArray("SkyLight", new byte[2048]);
            ListTag palette = new ListTag();
            for (int i = 0; i < 16; i++) {
                CompoundTag state = new CompoundTag();
                CompoundTag props = new CompoundTag();
                state.putString("Name", "minecraft:stone_variant_" + i);
                props.putString("axis", (i & 1) == 0 ? "x" : "z");
                state.put("Properties", props);
                palette.add(state);
            }
            int[] values = new int[4096];
            for (int i = 0; i < values.length; i++) {
                values[i] = (i / 64 + x + z + y + 4) & 15;
            }
            states.put("palette", palette);
            states.putLongArray("data", IndexCodec.packVanilla(values, 16));
            section.put("block_states", states);
            sections.add(section);
        }
        root.put("sections", sections);
        CompoundTag hm = new CompoundTag();
        long[] surface = new long[37];
        for (int col = 0; col < 256; col++) {
            surface[col / 7] |= ((long) (64 + (col + x + z) % 32)) << ((col % 7) * 9);
        }
        hm.putLongArray("WORLD_SURFACE", surface);
        root.put("Heightmaps", hm);
        return root;
    }

    private static byte[] zlib(CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            NbtIo.write(tag, out);
        }
        return bytes.toByteArray();
    }

    private static void setVersionAndUnit(Path cqs, int version, int unit) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(cqs.toFile(), "rw")) {
            byte[] header = new byte[512];
            raf.readFully(header);
            ByteBuffer.wrap(header).putInt(8, version);
            ByteBuffer.wrap(header).putInt(20, unit);
            CRC32 crc = new CRC32();
            crc.update(header, 0, 40);
            crc.update(header, 44, 512 - 44);
            ByteBuffer.wrap(header).putInt(40, (int) crc.getValue());
            raf.seek(0);
            raf.write(header);
        }
    }

    private Path createV1Region(String name, int chunkCount, boolean encodeV1Marker) throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve(name));
        Path cqs = folder.resolve("r.0.0.cqs");
        try (CompactRegion region = CompactRegion.open(cqs, 0, 0, true)) {
            region.flush();
        }
        setVersionAndUnit(cqs, 2, 512);
        try (CompactRegion region = CompactRegion.open(cqs, 0, 0, false)) {
            for (int i = 0; i < chunkCount; i++) {
                CompoundTag tag = chunk(i, 0);
                if (encodeV1Marker && i % 2 == 0) {
                    tag = ChunkCodec.encode(tag, OPTIONS, 512, 0).tag();
                }
                region.write(i, zlib(tag), 2, 1000 + i);
            }
            region.write(500, null, 0, 777);
            region.flush();
        }
        setVersionAndUnit(cqs, 1, 512);
        return folder;
    }

    private Path createV2Region(String name, int chunkCount) throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve(name));
        Path cqs = folder.resolve("r.0.0.cqs");
        try (CompactRegion region = CompactRegion.open(cqs, 0, 0, true)) {
            region.flush();
        }
        setVersionAndUnit(cqs, 2, 512);
        RegionStateDictionary dict = RegionStateDictionary.create();
        try (CompactRegion region = CompactRegion.open(cqs, 0, 0, false)) {
            for (int i = 0; i < chunkCount; i++) {
                CompoundTag tag = chunk(i, 0);
                SectionCodec.Encoded encoded = SectionCodec.encodeForStorage(tag, OPTIONS, dict);
                int codec = encoded.result().tag().contains(SectionCodec.KEY) ? 5
                        : encoded.result().tag().contains(ChunkCodec.KEY) ? 4 : 2;
                region.writeWithDictionary(i, encoded.payload(), codec, 2000 + i,
                        codec >= 4 ? dict.compressed() : null, CompactRegion.DICT_CODEC_STATES);
            }
            region.flush();
        }
        return folder;
    }

    @Test
    void upgradesV1AndV2AndEmptyRegionsAndIsIdempotent() throws Exception {
        // v1 >= 16 块（含 v1 marker + 纯 zlib）-> v3 + 64 KiB Zstd 字典 + codec 7
        Path v1Full = createV1Region("v1-full", 16, true);
        CqsSnapshot snap1 = CqsSnapshot.capture(v1Full, 0, 0);
        assertEquals(CqsSnapshot.UpgradeKind.FORMAT_UPGRADE, snap1.upgradeKind());
        PreparedUpgrade p1 = prepareUpgrade(snap1, OPTIONS, () -> false);
        assertNotEquals(snap1.regionId(), p1.targetRegionId());
        assertEquals(PublishResult.COMMITTED, publishUpgrade(p1, () -> false));
        assertFalse(Files.exists(pendingPath(v1Full, 0, 0)));
        assertFalse(Files.exists(p1.directory()));
        try (CompactRegion r = CompactRegion.open(v1Full.resolve("r.0.0.cqs"), 0, 0, false)) {
            assertEquals(3, r.version());
            assertEquals(64, r.payloadUnit());
            assertEquals(CompactRegion.DICT_CODEC_ZSTD, r.dictionaryCodec());
            assertEquals(777, r.timestamp(500));
            try (ZstdDictionary dict = ZstdDictionary.fromCompressed(r.dictionary())) {
                for (int i = 0; i < 16; i++) {
                    var rec = r.read(i);
                    assertEquals(CompactRegion.CODEC_ZSTD_DICT, rec.codec());
                    assertEquals(1000 + i, rec.timestamp());
                    assertEquals(chunk(i, 0), readNbt(rec.payload(), rec.codec(), null, dict));
                }
            }
        }
        // 幂等性：再次扫描必须 UP_TO_DATE
        CqsSnapshot after1 = CqsSnapshot.capture(v1Full, 0, 0);
        assertEquals(CqsSnapshot.UpgradeKind.UP_TO_DATE, after1.upgradeKind());
        assertFalse(after1.needsUpgrade());

        // v2 (codec 4/5) < 16 块 -> v3 + codec 6
        Path v2Small = createV2Region("v2-small", 4);
        CqsSnapshot snap2 = CqsSnapshot.capture(v2Small, 0, 0);
        assertEquals(CqsSnapshot.UpgradeKind.FORMAT_UPGRADE, snap2.upgradeKind());
        PreparedUpgrade p2 = prepareUpgrade(snap2, OPTIONS, () -> false);
        assertEquals(PublishResult.COMMITTED, publishUpgrade(p2, () -> false));
        try (CompactRegion r = CompactRegion.open(v2Small.resolve("r.0.0.cqs"), 0, 0, false)) {
            assertEquals(3, r.version());
            assertEquals(0, r.dictionaryCodec());
            for (int i = 0; i < 4; i++) {
                var rec = r.read(i);
                assertEquals(CompactRegion.CODEC_ZSTD, rec.codec());
                assertEquals(chunk(i, 0), readNbt(rec.payload(), rec.codec(), null, null));
            }
        }
        assertEquals(CqsSnapshot.UpgradeKind.UP_TO_DATE, CqsSnapshot.capture(v2Small, 0, 0).upgradeKind());

        // 空 v1 区域无条件升级为 v3，不因无体积收益跳过
        Path v1Empty = createV1Region("v1-empty", 0, false);
        CqsSnapshot snapEmpty = CqsSnapshot.capture(v1Empty, 0, 0);
        assertTrue(snapEmpty.requiresFormatUpgrade());
        PreparedUpgrade pEmpty = prepareUpgrade(snapEmpty, OPTIONS, () -> false);
        assertEquals(PublishResult.COMMITTED, publishUpgrade(pEmpty, () -> false));
        try (CompactRegion r = CompactRegion.open(v1Empty.resolve("r.0.0.cqs"), 0, 0, false)) {
            assertEquals(3, r.version());
            assertEquals(777, r.timestamp(500));
        }
        assertEquals(CqsSnapshot.UpgradeKind.UP_TO_DATE, CqsSnapshot.capture(v1Empty, 0, 0).upgradeKind());
    }

    @Test
    void everyBuildAndUpgradeFailureBoundaryRecoversDeterministically() throws Exception {
        for (CompactRegion.BuildStage stop : CompactRegion.BuildStage.values()) {
            Path folder = createV1Region("build-fail-" + stop, 4, true);
            CqsSnapshot snap = CqsSnapshot.capture(folder, 0, 0);
            assertThrows(PowerLoss.class, () -> prepareUpgrade(snap, OPTIONS, () -> false, stage -> {
                if (stage == stop) throw new PowerLoss();
            }));
            assertEquals(snap.regionId(), CqsSnapshot.capture(folder, 0, 0).regionId());
            assertArrayEquals(snap.fingerprint(), CqsSnapshot.capture(folder, 0, 0).fingerprint());
            assertFalse(Files.exists(pendingPath(folder, 0, 0)));
        }

        for (UpgradeStage stop : UpgradeStage.values()) {
            for (boolean ioFailure : new boolean[]{false, true}) {
                Path folder = createV1Region("pub-fail-" + stop + "-" + ioFailure, 4, true);
                CqsSnapshot snap = CqsSnapshot.capture(folder, 0, 0);
                PreparedUpgrade prepared = prepareUpgrade(snap, OPTIONS, () -> false);
                Throwable thrown = assertThrows(Throwable.class, () -> publishUpgrade(prepared, () -> false, stage -> {
                    if (stage == stop) {
                        if (ioFailure) throw new IOException("injected IO");
                        throw new PowerLoss();
                    }
                }));
                assertEquals(ioFailure ? IOException.class : PowerLoss.class, thrown.getClass());
                boolean expectedCommit = stop.ordinal() >= UpgradeStage.TARGET_CQS_MOVED.ordinal();
                Recovery rec = recover(folder, 0, 0);
                if (Files.exists(pendingPath(folder, 0, 0))) fail("Journal remained after recover at " + stop);
                CqsSnapshot after = CqsSnapshot.capture(folder, 0, 0);
                if (expectedCommit) {
                    assertEquals(prepared.targetRegionId(), after.regionId());
                    assertEquals(3, after.version());
                    assertFalse(Files.exists(prepared.directory()));
                } else {
                    if (ioFailure) assertEquals(Recovery.NONE, rec);
                    else assertEquals(stop == UpgradeStage.JOURNAL_CREATED || stop == UpgradeStage.JOURNAL_FORCED
                            ? Recovery.NONE : Recovery.ROLLED_BACK, rec);
                    assertEquals(snap.regionId(), after.regionId());
                    assertEquals(1, after.version());
                    assertArrayEquals(snap.fingerprint(), after.fingerprint());
                }
            }
        }
    }

    @Test
    void detectsConcurrentChangeCancellationAndBadBackupUuid() throws Exception {
        Path folder = createV1Region("changed", 4, false);
        CqsSnapshot snap = CqsSnapshot.capture(folder, 0, 0);
        PreparedUpgrade prepared = prepareUpgrade(snap, OPTIONS, () -> false);
        // 仅修改空槽时间戳也必须判定 CHANGED
        try (CompactRegion r = CompactRegion.open(folder.resolve("r.0.0.cqs"), 0, 0, false)) {
            r.write(999, null, 0, 12345);
        }
        assertEquals(PublishResult.CHANGED, publishUpgrade(prepared, () -> false));
        discardUpgrade(prepared);
        assertFalse(Files.exists(prepared.directory()));

        // 取消清理 prepared 且不中断线程
        Path cancelFolder = createV1Region("cancel", 4, false);
        CqsSnapshot cancelSnap = CqsSnapshot.capture(cancelFolder, 0, 0);
        AtomicInteger calls = new AtomicInteger();
        assertThrows(Cancelled.class, () -> prepareUpgrade(cancelSnap, OPTIONS, () -> calls.incrementAndGet() > 2));
        assertFalse(Thread.currentThread().isInterrupted());
        assertEquals(cancelSnap.regionId(), CqsSnapshot.capture(cancelFolder, 0, 0).regionId());
    }

    @Test
    void badBackupUuidUnknownBackupAndSameUuidJournalFailClosed() throws Exception {
        // 1. sourceRegionId == targetRegionId 的 Journal v2 必须拒绝
        Path sameId = createV1Region("same-uuid", 2, false);
        CqsSnapshot sameSnap = CqsSnapshot.capture(sameId, 0, 0);
        UUID txId = UUID.randomUUID();
        ByteBuffer j = ByteBuffer.allocate(104);
        j.put("CSQMIG01".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(2);
        j.putLong(txId.getMostSignificantBits()).putLong(txId.getLeastSignificantBits());
        j.putLong(sameSnap.regionId().getMostSignificantBits()).putLong(sameSnap.regionId().getLeastSignificantBits());
        j.putLong(sameSnap.regionId().getMostSignificantBits()).putLong(sameSnap.regionId().getLeastSignificantBits());
        j.putInt(0).putInt(0).put(sameSnap.fingerprint());
        CRC32 crc = new CRC32();
        crc.update(j.array(), 0, 100);
        j.putInt((int) crc.getValue());
        Files.write(pendingPath(sameId, 0, 0), j.array());
        assertThrows(IOException.class, () -> recover(sameId, 0, 0));

        // 2. 提交后 original/ 含未知文件时 fail-closed（不误删未知文件、保留日志）
        Path unknownDir = createV1Region("unknown-backup", 2, false);
        CqsSnapshot uSnap = CqsSnapshot.capture(unknownDir, 0, 0);
        PreparedUpgrade uPrep = prepareUpgrade(uSnap, OPTIONS, () -> false);
        assertThrows(PowerLoss.class, () -> publishUpgrade(uPrep, () -> false, stage -> {
            if (stage == UpgradeStage.TARGET_CQS_MOVED) throw new PowerLoss();
        }));
        Path stranger = uPrep.directory().resolve("original").resolve("unexpected.txt");
        Files.writeString(stranger, "keep");
        assertThrows(IOException.class, () -> recover(unknownDir, 0, 0));
        assertTrue(Files.exists(stranger));
        assertTrue(Files.exists(pendingPath(unknownDir, 0, 0)));

        // 3. 提交后写入新区块改变文件指纹，重入 recover() 仍前滚并保留新数据
        Path postCommit = createV1Region("post-commit-write", 2, false);
        CqsSnapshot pcSnap = CqsSnapshot.capture(postCommit, 0, 0);
        PreparedUpgrade pcPrep = prepareUpgrade(pcSnap, OPTIONS, () -> false);
        assertThrows(PowerLoss.class, () -> publishUpgrade(pcPrep, () -> false, stage -> {
            if (stage == UpgradeStage.TARGET_CQS_MOVED) throw new PowerLoss();
        }));
        CompoundTag fresh = chunk(5, 0);
        try (CompactRegion r = CompactRegion.open(postCommit.resolve("r.0.0.cqs"), 0, 0, false)) {
            r.write(5, ZstdCodec.compressNbt(fresh, ZstdCodec.FAST_LEVEL), CompactRegion.CODEC_ZSTD, 9999);
            r.flush();
        }
        assertEquals(Recovery.COMMITTED, recover(postCommit, 0, 0));
        assertEquals(pcPrep.targetRegionId(), CqsSnapshot.capture(postCommit, 0, 0).regionId());
        try (CompactRegion r = CompactRegion.open(postCommit.resolve("r.0.0.cqs"), 0, 0, false)) {
            assertEquals(9999, r.timestamp(5));
        }

        // 4. 提交后 original/ 中备份 UUID 被篡改时 fail-closed
        Path badUuid = createV1Region("bad-backup-uuid", 2, false);
        CqsSnapshot bSnap = CqsSnapshot.capture(badUuid, 0, 0);
        PreparedUpgrade bPrep = prepareUpgrade(bSnap, OPTIONS, () -> false);
        assertThrows(PowerLoss.class, () -> publishUpgrade(bPrep, () -> false, stage -> {
            if (stage == UpgradeStage.TARGET_CQS_MOVED) throw new PowerLoss();
        }));
        Path backupCqs = bPrep.directory().resolve("original").resolve("r.0.0.cqs");
        try (RandomAccessFile raf = new RandomAccessFile(backupCqs.toFile(), "rw")) {
            byte[] header = new byte[512];
            raf.readFully(header);
            ByteBuffer.wrap(header).putLong(24, bSnap.regionId().getMostSignificantBits() ^ 1L);
            CRC32 hcrc = new CRC32();
            hcrc.update(header, 0, 40);
            hcrc.update(header, 44, 512 - 44);
            ByteBuffer.wrap(header).putInt(40, (int) hcrc.getValue());
            raf.seek(0);
            raf.write(header);
        }
        assertThrows(IOException.class, () -> recover(badUuid, 0, 0));
        assertTrue(Files.exists(backupCqs));
        assertTrue(Files.exists(pendingPath(badUuid, 0, 0)));
    }

    @Test
    void preservesOversizedStandardChunkWithoutFailing() throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("large65m"));
        Path cqs = folder.resolve("r.0.0.cqs");
        CompoundTag large = new CompoundTag();
        large.putString("Status", "minecraft:full");
        large.putInt("xPos", 0);
        large.putInt("zPos", 0);
        large.putByteArray("mod:large", new byte[65 * 1024 * 1024]);
        try (CompactRegion region = CompactRegion.open(cqs, 0, 0, true)) {
            region.flush();
        }
        setVersionAndUnit(cqs, 2, 512);
        try (CompactRegion region = CompactRegion.open(cqs, 0, 0, false)) {
            region.write(0, zlib(large), 2, 55);
            for (int i = 1; i <= 16; i++) {
                region.write(i, zlib(chunk(i, 0)), 2, 100 + i);
            }
            region.flush();
        }
        setVersionAndUnit(cqs, 1, 512);
        CqsSnapshot snap = CqsSnapshot.capture(folder, 0, 0);
        PreparedUpgrade prepared = prepareUpgrade(snap, OPTIONS, () -> false);
        assertEquals(PublishResult.COMMITTED, publishUpgrade(prepared, () -> false));
        try (CompactRegion r = CompactRegion.open(cqs, 0, 0, false)) {
            assertEquals(3, r.version());
            assertEquals(CompactRegion.DICT_CODEC_ZSTD, r.dictionaryCodec());
            var rec = r.read(0);
            assertEquals(2, rec.codec());
            assertEquals(55, rec.timestamp());
        }
        // 二次升级幂等：仅含保留大块时返回 UP_TO_DATE 且 UUID 与文件不变
        CqsSnapshot snap2 = CqsSnapshot.capture(folder, 0, 0);
        PreparedUpgrade p2 = prepareUpgrade(snap2, OPTIONS, () -> false);
        assertEquals(PublishResult.UP_TO_DATE, publishUpgrade(p2, () -> false));
        discardUpgrade(p2);
        assertEquals(prepared.targetRegionId(), CqsSnapshot.capture(folder, 0, 0).regionId());
    }

    @Test
    void upgradesRealV1AndV2SamplesEndToEnd() throws Exception {
        Path realV1 = Path.of("validation/migration/r.-11.-5/r.-11.-5/r.-11.-5.cqs");
        Path realV2 = Path.of("validation/background-0.6.0/samples/overworld/r.-11.-5.cqs");
        if (Files.exists(realV1)) {
            Path dir = Files.createDirectory(tempDir.resolve("real-v1"));
            Files.copy(realV1, dir.resolve("r.-11.-5.cqs"));
            Files.copy(CompactRegion.ownerPath(realV1), dir.resolve("r.-11.-5.cqs.owner"));
            CqsSnapshot snap = CqsSnapshot.capture(dir, -11, -5);
            assertEquals(1, snap.version());
            PreparedUpgrade p = prepareUpgrade(snap, OPTIONS, () -> false);
            assertEquals(PublishResult.COMMITTED, publishUpgrade(p, () -> false));
            CqsSnapshot after = CqsSnapshot.capture(dir, -11, -5);
            assertEquals(3, after.version());
            assertEquals(CompactRegion.DICT_CODEC_ZSTD, after.dictionaryCodec());
            assertEquals(CqsSnapshot.UpgradeKind.UP_TO_DATE, after.upgradeKind());
        }
        if (Files.exists(realV2)) {
            Path dir = Files.createDirectory(tempDir.resolve("real-v2"));
            Files.copy(realV2, dir.resolve("r.-11.-5.cqs"));
            Files.copy(CompactRegion.ownerPath(realV2), dir.resolve("r.-11.-5.cqs.owner"));
            CqsSnapshot snap = CqsSnapshot.capture(dir, -11, -5);
            assertEquals(2, snap.version());
            PreparedUpgrade p = prepareUpgrade(snap, OPTIONS, () -> false);
            assertEquals(PublishResult.COMMITTED, publishUpgrade(p, () -> false));
            CqsSnapshot after = CqsSnapshot.capture(dir, -11, -5);
            assertEquals(3, after.version());
            assertEquals(CompactRegion.DICT_CODEC_ZSTD, after.dictionaryCodec());
            assertEquals(CqsSnapshot.UpgradeKind.UP_TO_DATE, after.upgradeKind());
        }
    }
}
