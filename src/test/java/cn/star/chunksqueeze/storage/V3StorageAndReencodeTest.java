package cn.star.chunksqueeze.storage;

import cn.star.chunksqueeze.codec.ChunkCodec;
import cn.star.chunksqueeze.codec.HeightmapCodec;
import cn.star.chunksqueeze.codec.IndexCodec;
import cn.star.chunksqueeze.codec.ZstdCodec;
import cn.star.chunksqueeze.codec.ZstdDictionary;
import cn.star.chunksqueeze.migration.McaSnapshot;
import cn.star.chunksqueeze.migration.MigrationTransaction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class V3StorageAndReencodeTest {
    @TempDir Path tempDir;
    private static final ChunkCodec.Options OPTIONS = new ChunkCodec.Options(0, false);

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
                state.putString("Name", "minecraft:stone_variant_long_name_" + i);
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

        CompoundTag heightmaps = new CompoundTag();
        heightmaps.putLongArray("WORLD_SURFACE", packHeightmap(x, z, 0));
        heightmaps.putLongArray("MOTION_BLOCKING", packHeightmap(x, z, 2));
        root.put("Heightmaps", heightmaps);
        return root;
    }

    private static long[] packHeightmap(int cx, int cz, int offset) {
        long[] out = new long[37];
        for (int col = 0; col < 256; col++) {
            int h = 64 + offset + ((col & 15) + cx * 3 + (col >>> 4) + cz) % 48;
            out[col / 7] |= ((long) h) << ((col % 7) * 9);
        }
        return out;
    }

    private static ZstdDictionary trainFixtureDict() throws IOException {
        List<byte[]> samples = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            samples.add(ChunkCodec.serialize(chunk(i, 0)));
        }
        ZstdDictionary dict = ZstdDictionary.train(samples, ZstdDictionary.DEFAULT_DICT_BYTES);
        assertNotNull(dict);
        return dict;
    }

    @SuppressWarnings("unchecked")
    private static CompactRegion region(CompactRegionStore store) throws Exception {
        var field = CompactRegionStore.class.getDeclaredField("regions");
        field.setAccessible(true);
        return ((Map<Long, CompactRegion>) field.get(store)).get(0L);
    }

    @Test
    void v3HeaderUses64ByteAlignmentAndRejectsMismatchedUnit() throws Exception {
        Path file = tempDir.resolve("r.0.0.cqs");
        try (CompactRegion r = CompactRegion.open(file, 0, 0, true)) {
            assertEquals(3, r.version());
            assertEquals(64, r.payloadUnit());
            byte[] p0 = new byte[100];
            byte[] p1 = new byte[200];
            new Random(1).nextBytes(p0);
            new Random(2).nextBytes(p1);
            r.write(0, p0, CompactRegion.CODEC_ZSTD, 11);
            r.write(1, p1, CompactRegion.CODEC_ZSTD, 22);
            r.flush();
            // 100 对齐 64 -> 128；200 尾块在 flush 后截断不补 padding。
            assertEquals(CompactRegion.DATA_START + 128 + 200, Files.size(file));
        }

        // 篡改 header unit=512（对 v3 非法），应拒绝打开。
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            byte[] header = new byte[512];
            raf.readFully(header);
            ByteBuffer.wrap(header).putInt(20, 512);
            var crc = new java.util.zip.CRC32();
            crc.update(header, 0, 40);
            crc.update(header, 44, 512 - 44);
            ByteBuffer.wrap(header).putInt(40, (int) crc.getValue());
            raf.seek(0);
            raf.write(header);
        }
        assertThrows(IOException.class, () -> CompactRegion.open(file, 0, 0, false));
    }

    @Test
    void v3ZstdDictionaryFourStageRecoveryAndMutexConstraints() throws Exception {
        try (ZstdDictionary dict = trainFixtureDict()) {
            byte[] compressedDict = dict.compressed();
            byte[] payload0;
            try (var comp = dict.newCompressor(ZstdCodec.COMPACT_LEVEL)) {
                payload0 = ZstdCodec.compressNbt(chunk(0, 0), comp);
            }
            byte[] plainZstd = ZstdCodec.compressNbt(chunk(1, 0), ZstdCodec.FAST_LEVEL);

            for (CompactRegion.Stage stop : CompactRegion.Stage.values()) {
                Path file = tempDir.resolve("zstd-" + stop).resolve("r.0.0.cqs");
                try (CompactRegion r = CompactRegion.open(file, 0, 0, true)) {
                    r.write(0, plainZstd, CompactRegion.CODEC_ZSTD, 1);
                    r.setFaultInjector(stage -> { if (stage == stop) throw new IOException("injected"); });
                    assertThrows(IOException.class, () -> r.writeWithDictionary(
                            0, payload0, CompactRegion.CODEC_ZSTD_DICT, 2, compressedDict, CompactRegion.DICT_CODEC_ZSTD));
                }
                try (CompactRegion r = CompactRegion.open(file, 0, 0, false)) {
                    boolean published = stop.ordinal() >= CompactRegion.Stage.FIRST_COMMIT_FORCED.ordinal();
                    assertEquals(published ? CompactRegion.DICT_CODEC_ZSTD : 0, r.dictionaryCodec());
                    assertEquals(published ? CompactRegion.CODEC_ZSTD_DICT : CompactRegion.CODEC_ZSTD, r.read(0).codec());
                    assertEquals(published ? 2 : 1, r.timestamp(0));
                    if (published) {
                        assertThrows(IOException.class, () -> r.write(1, plainZstd, 4, 3));
                        assertThrows(IOException.class, () -> r.write(1, plainZstd, 5, 3));
                        assertThrows(IOException.class, () -> r.writeWithDictionary(
                                1, payload0, CompactRegion.CODEC_ZSTD_DICT, 3, compressedDict, CompactRegion.DICT_CODEC_ZSTD));
                        // 无字典 codec 6 可与 Zstd 字典合法共存。
                        r.write(1, plainZstd, CompactRegion.CODEC_ZSTD, 4);
                        assertEquals(CompactRegion.CODEC_ZSTD, r.read(1).codec());
                    }
                }
            }
        }
    }

    @Test
    void compactIfWastefulUsesNewThreshold() throws Exception {
        Path file = tempDir.resolve("waste").resolve("r.0.0.cqs");
        byte[] keep = new byte[1024 * 1024];
        byte[] drop = new byte[300 * 1024];
        new Random(42).nextBytes(keep);
        new Random(43).nextBytes(drop);
        try (CompactRegion r = CompactRegion.open(file, 0, 0, true)) {
            r.write(0, drop, CompactRegion.CODEC_ZSTD, 1);
            r.write(1, keep, CompactRegion.CODEC_ZSTD, 2);
            r.write(0, null, 0, 3);
            // 空洞 300 KiB >= max(256 KiB, ~1.36 MiB / 12 ≈ 116 KiB)，旧阈值 1 MiB 不会整理，新阈值会整理。
            assertTrue(r.compactIfWasteful());
            assertArrayEquals(keep, r.read(1).payload());
            assertNull(r.read(0));
        }
    }

    @Test
    void writeDeferredUsesZstd3AndTrainsImmutableDictAt16Chunks() throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("store16"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (BackgroundReencoder worker = new BackgroundReencoder(1, 128, 0, failure::set);
             CompactRegionStore store = new CompactRegionStore(folder, worker)) {
            for (int i = 0; i < 16; i++) {
                store.writeDeferred(new ChunkPos(i, 0), chunk(i, 0), OPTIONS);
            }
            assertTrue(worker.awaitIdle(30_000));
            assertNull(failure.get());
            CompactRegion r = region(store);
            assertEquals(3, r.version());
            assertEquals(CompactRegion.DICT_CODEC_ZSTD, r.dictionaryCodec());
            assertNotNull(r.dictionary());
            int dictEncoded = 0;
            for (int i = 0; i < 16; i++) {
                int codec = r.read(i).codec();
                assertTrue(codec == CompactRegion.CODEC_ZSTD || codec == CompactRegion.CODEC_ZSTD_DICT);
                if (codec == CompactRegion.CODEC_ZSTD_DICT) dictEncoded++;
                assertEquals(chunk(i, 0), store.read(new ChunkPos(i, 0)));
            }
            assertTrue(dictEncoded > 0);
            // 已绑定 Zstd 字典的区域拒绝混用旧状态字典写入。
            assertThrows(IOException.class, () -> store.writeEncoded(new ChunkPos(0, 1), chunk(0, 1), OPTIONS));
            // 拒绝含 HeightmapCodec.KEY 的外部写入。
            CompoundTag marked = HeightmapCodec.encode(chunk(0, 2));
            assertTrue(marked.contains(HeightmapCodec.KEY));
            assertThrows(IOException.class, () -> store.writeDeferred(new ChunkPos(0, 2), marked, OPTIONS));
            assertThrows(IOException.class, () -> store.write(new ChunkPos(0, 2), marked));
        }
    }

    @Test
    void smallChunksFallbackCleanlyWhenZstdTrainingReturnsNull() throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("tiny16"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (BackgroundReencoder worker = new BackgroundReencoder(1, 128, 0, failure::set);
             CompactRegionStore store = new CompactRegionStore(folder, worker)) {
            for (int i = 0; i < 16; i++) {
                CompoundTag tiny = new CompoundTag();
                tiny.putString("Status", "minecraft:full");
                tiny.putInt("xPos", i);
                tiny.putInt("zPos", 0);
                store.writeDeferred(new ChunkPos(i, 0), tiny, OPTIONS);
            }
            assertTrue(worker.awaitIdle(15_000));
            assertNull(failure.get());
            assertEquals(0, region(store).dictionaryCodec());
            for (int i = 0; i < 16; i++) {
                assertEquals(CompactRegion.CODEC_ZSTD, region(store).read(i).codec());
                assertEquals(i, store.read(new ChunkPos(i, 0)).getInt("xPos"));
            }
        }
    }

    @Test
    void zstdDictionaryCacheRetainReleasePreventsUafOnEviction() throws Exception {
        ZstdDictionaryCache cache = new ZstdDictionaryCache(1);
        Path f0 = tempDir.resolve("c0").resolve("r.0.0.cqs");
        Path f1 = tempDir.resolve("c1").resolve("r.0.0.cqs");
        try (CompactRegion r0 = CompactRegion.open(f0, 0, 0, true);
             CompactRegion r1 = CompactRegion.open(f1, 0, 0, true);
             ZstdDictionary d0 = trainFixtureDict();
             ZstdDictionary d1 = trainFixtureDict()) {
            cache.put(r0, d0);
            try (ZstdDictionary held = cache.acquire(r0)) {
                assertNotNull(held);
                // 驱逐 r0，但 held 仍持有引用，解压必须依然安全。
                cache.put(r1, d1);
                assertNull(cache.acquire(r0));
                assertEquals(1, cache.size());
                byte[] compressed;
                try (var comp = d0.newCompressor(ZstdCodec.FAST_LEVEL)) {
                    compressed = ZstdCodec.compressNbt(chunk(0, 0), comp);
                }
                assertEquals(chunk(0, 0), ZstdCodec.readNbt(compressed, held, ChunkCodec.MAX_BYTES));
            }
            cache.clear();
            assertEquals(0, cache.size());
        }
    }

    @Test
    void v3LargeStandardNbtIsSkippedByBackgroundAndRemainsReadable() throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("large65m"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (BackgroundReencoder worker = new BackgroundReencoder(1, 128, 0, failure::set);
             CompactRegionStore store = new CompactRegionStore(folder, worker)) {
            CompoundTag large = new CompoundTag();
            large.putString("Status", "minecraft:full");
            large.putByteArray("mod:large", new byte[65 * 1024 * 1024]);
            store.writeDeferred(new ChunkPos(0, 0), large, OPTIONS);
            assertTrue(worker.awaitIdle(15_000));
            assertNull(failure.get());
            assertEquals(CompactRegion.CODEC_ZSTD, region(store).read(0).codec());
            assertEquals(65 * 1024 * 1024, store.read(new ChunkPos(0, 0)).getByteArray("mod:large").length);
        }
    }

    @Test
    void v3PreEncodedHeightmapChunkCanUpgradeToCodec7AfterTraining() throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("hmUpgrade"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (BackgroundReencoder worker = new BackgroundReencoder(1, 128, 500, failure::set);
             CompactRegionStore store = new CompactRegionStore(folder, worker)) {
            // 先写入 1 个带 HeightmapCodec.KEY 的 codec=6 区块（模拟 <16 块阶段已优化的区块）。
            store.writeDeferred(new ChunkPos(0, 0), chunk(0, 0), OPTIONS);
            CompoundTag hmEncoded = HeightmapCodec.encode(chunk(0, 0));
            assertTrue(hmEncoded.contains(HeightmapCodec.KEY));
            byte[] hmZstd = ZstdCodec.compressNbt(hmEncoded, ZstdCodec.COMPACT_LEVEL);
            region(store).write(0, hmZstd, CompactRegion.CODEC_ZSTD, 100);
            for (int i = 1; i < 16; i++) {
                store.writeDeferred(new ChunkPos(i, 0), chunk(i, 0), OPTIONS);
            }
            assertTrue(worker.awaitIdle(30_000));
            assertNull(failure.get());
            assertEquals(CompactRegion.DICT_CODEC_ZSTD, region(store).dictionaryCodec());
            assertEquals(chunk(0, 0), store.read(new ChunkPos(0, 0)));
        }
    }

    @Test
    void v2Codec5WithBothSectionAndChunkV2MarkersReadsCleanly() throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("v2codec5"));
        CompoundTag original0 = chunk(0, 0);
        // 基于 original0 仅改第 0 个 section 的 palette 项，使其同时产生 SectionCodec.KEY 与 ChunkCodec.KEY (v2)。
        CompoundTag modified1 = original0.copy();
        modified1.putInt("xPos", 1);
        CompoundTag diffState = new CompoundTag();
        diffState.putString("Name", "minecraft:diamond_block");
        modified1.getList("sections", 10).getCompound(0)
                .getCompound("block_states").getList("palette", 10).set(0, diffState);
        try (CompactRegion ignored = CompactRegion.open(folder.resolve("r.0.0.cqs"), 0, 0, true, true, 2)) {
        }
        try (CompactRegionStore store = new CompactRegionStore(folder)) {
            store.writeEncoded(new ChunkPos(0, 0), original0, OPTIONS);
            store.writeEncoded(new ChunkPos(1, 0), modified1, OPTIONS);
            assertEquals(original0, store.read(new ChunkPos(0, 0)));
            assertEquals(modified1, store.read(new ChunkPos(1, 0)));
        }
        try (CompactRegion r = CompactRegion.open(folder.resolve("r.0.0.cqs"), 0, 0, false)) {
            assertEquals(2, r.version());
            assertEquals(5, r.read(1).codec());
        }
        try (CompactRegionStore reopened = new CompactRegionStore(folder)) {
            assertEquals(original0, reopened.read(new ChunkPos(0, 0)));
            assertEquals(modified1, reopened.read(new ChunkPos(1, 0)));
        }
    }

    @Test
    void migrationCreatesV3WithZstdDictionaryAt16Chunks() throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("mig16"));
        Path mca = folder.resolve("r.0.0.mca");
        try (RandomAccessFile file = new RandomAccessFile(mca.toFile(), "rw")) {
            file.setLength(256L * 1024);
            long sector = 2;
            for (int i = 0; i < 16; i++) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
                    net.minecraft.nbt.NbtIo.write(chunk(i, 0), out);
                }
                byte[] payload = bytes.toByteArray();
                int sectors = (payload.length + 5 + 4095) / 4096;
                file.seek(i * 4L);
                file.writeInt((int) ((sector << 8) | sectors));
                file.seek(4096 + i * 4L);
                file.writeInt(500 + i);
                file.seek(sector * 4096L);
                file.writeInt(payload.length + 1);
                file.writeByte(2);
                file.write(payload);
                sector += sectors;
            }
        }
        McaSnapshot snapshot = McaSnapshot.capture(folder, 0, 0);
        var prepared = MigrationTransaction.prepare(snapshot, OPTIONS, true, () -> false);
        assertEquals(MigrationTransaction.PublishResult.COMMITTED, MigrationTransaction.publish(prepared, () -> false));
        try (CompactRegion r = CompactRegion.open(folder.resolve("r.0.0.cqs"), 0, 0, false)) {
            assertEquals(3, r.version());
            assertEquals(64, r.payloadUnit());
            assertEquals(CompactRegion.DICT_CODEC_ZSTD, r.dictionaryCodec());
            try (ZstdDictionary dict = ZstdDictionary.fromCompressed(r.dictionary())) {
                for (int i = 0; i < 16; i++) {
                    var rec = r.read(i);
                    assertEquals(CompactRegion.CODEC_ZSTD_DICT, rec.codec());
                    assertEquals(500 + i, rec.timestamp());
                    assertEquals(chunk(i, 0), MigrationTransaction.readNbt(rec.payload(), rec.codec(), null, dict));
                }
            }
        }
    }
}
