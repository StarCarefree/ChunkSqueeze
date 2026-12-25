package cn.star.chunksqueeze.codec;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import net.minecraft.nbt.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ZstdCodecTest {
    @Test
    void roundTripsRawNbtAndRejectsTrailingOrUnknownSize() throws Exception {
        CompoundTag original = CodecTest.fixture();
        byte[] compressed = ZstdCodec.compressNbt(original, ZstdCodec.FAST_LEVEL);
        assertEquals(original, ZstdCodec.readNbt(compressed, null, ChunkCodec.MAX_BYTES));

        byte[] trailing = Arrays.copyOf(compressed, compressed.length + 1);
        assertThrows(IOException.class, () -> ZstdCodec.decompress(trailing, null, ChunkCodec.MAX_BYTES));

        byte[] concatenated = new byte[compressed.length * 2];
        System.arraycopy(compressed, 0, concatenated, 0, compressed.length);
        System.arraycopy(compressed, 0, concatenated, compressed.length, compressed.length);
        assertThrows(IOException.class, () -> ZstdCodec.decompress(concatenated, null, ChunkCodec.MAX_BYTES));

        byte[] raw = ChunkCodec.serialize(original);
        assertThrows(IOException.class, () -> ZstdCodec.decompress(compressed, null, raw.length - 1));

        // 构造无 contentSize 帧头（streaming 方式）确保解压端拒绝未知大小。
        byte[] streamingFrame = streamWithoutContentSize(raw);
        assertEquals(-1L, Zstd.getFrameContentSize(streamingFrame));
        assertThrows(IOException.class, () -> ZstdCodec.decompress(streamingFrame, null, ChunkCodec.MAX_BYTES));

        // 拼接 0 字节空帧也必须被拒绝。
        byte[] emptyFrame = ZstdCodec.compress(new byte[0], ZstdCodec.FAST_LEVEL);
        byte[] withEmptyFrame = new byte[compressed.length + emptyFrame.length];
        System.arraycopy(compressed, 0, withEmptyFrame, 0, compressed.length);
        System.arraycopy(emptyFrame, 0, withEmptyFrame, compressed.length, emptyFrame.length);
        assertThrows(IOException.class, () -> ZstdCodec.decompress(withEmptyFrame, null, ChunkCodec.MAX_BYTES));
    }

    @Test
    void trainsDictionaryRoundTripsAndEnforcesRefCountAndDictId() throws Exception {
        List<byte[]> samples = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            CompoundTag chunk = CodecTest.fixture();
            chunk.putInt("xPos", i);
            chunk.putInt("zPos", i * 2);
            samples.add(ChunkCodec.serialize(chunk));
        }

        try (ZstdDictionary trained = ZstdDictionary.train(samples, ZstdDictionary.DEFAULT_DICT_BYTES)) {
            assertNotNull(trained);
            assertNotEquals(0L, trained.dictId());

            byte[] saved = trained.compressed();
            try (ZstdDictionary loaded = ZstdDictionary.fromCompressed(saved);
                 ZstdDictCompress compressor = loaded.newCompressor(ZstdCodec.COMPACT_LEVEL)) {
                assertEquals(trained.dictId(), loaded.dictId());

                CompoundTag chunk = CodecTest.fixture();
                chunk.putInt("xPos", 99);
                byte[] dictPayload = ZstdCodec.compressNbt(chunk, compressor);
                assertEquals(chunk, ZstdCodec.readNbt(dictPayload, loaded, ChunkCodec.MAX_BYTES));
                assertThrows(IOException.class, () -> ZstdCodec.readNbt(dictPayload, null, ChunkCodec.MAX_BYTES));

                byte[] plainPayload = ZstdCodec.compressNbt(chunk, ZstdCodec.FAST_LEVEL);
                assertThrows(IOException.class, () -> ZstdCodec.readNbt(plainPayload, loaded, ChunkCodec.MAX_BYTES));

                loaded.retain();
                loaded.release();
                assertEquals(chunk, ZstdCodec.readNbt(dictPayload, loaded, ChunkCodec.MAX_BYTES));
            }
        }
    }

    @Test
    void trainReturnsNullForInsufficientSamples() throws Exception {
        assertNull(ZstdDictionary.train(List.of(), ZstdDictionary.DEFAULT_DICT_BYTES));
        assertNull(ZstdDictionary.train(List.of("tiny".getBytes(StandardCharsets.UTF_8)), ZstdDictionary.DEFAULT_DICT_BYTES));
    }

    @Test
    void encodeCompactHandlesHeightmapsAndDecodesBack() throws Exception {
        CompoundTag original = CodecTest.fixture();
        CompoundTag heightmaps = new CompoundTag();
        long[] ws = new long[37];
        long[] mb = new long[37];
        for (int col = 0; col < 256; col++) {
            int h = 60 + (col % 16) * 2 + (col / 16);
            ws[col / 7] |= ((long) h) << ((col % 7) * 9);
            mb[col / 7] |= ((long) (h - 1)) << ((col % 7) * 9);
        }
        heightmaps.putLongArray("WORLD_SURFACE", ws);
        heightmaps.putLongArray("MOTION_BLOCKING", mb);
        original.put("Heightmaps", heightmaps);

        ZstdCodec.FastEncodeResult result = ZstdCodec.encodeCompact(original, null, null);
        assertTrue(result.rawNbtBytes() > 0);
        assertTrue(result.payload().length > 0);

        CompoundTag stored = ZstdCodec.readNbt(result.payload(), null, ChunkCodec.MAX_BYTES);
        CompoundTag restored = HeightmapCodec.decodeInPlace(stored);
        assertEquals(original, restored);

        CompoundTag bad = original.copy();
        bad.put(HeightmapCodec.KEY, new CompoundTag());
        assertThrows(IOException.class, () -> ZstdCodec.encodeCompact(bad, null, null));
    }

    @Test
    void compressNbtToMatchesCompressNbtAndShrinksOversizedBuffers() throws Exception {
        CompoundTag original = CodecTest.fixture();
        byte[] expected = ZstdCodec.compressNbt(original, ZstdCodec.FAST_LEVEL);
        byte[][] captured = new byte[1][];
        ZstdCodec.compressNbtTo(original, ZstdCodec.FAST_LEVEL,
                (buf, off, len) -> captured[0] = Arrays.copyOfRange(buf, off, off + len));
        assertArrayEquals(expected, captured[0]);
        assertEquals(original, ZstdCodec.readNbt(captured[0], null, ChunkCodec.MAX_BYTES));

        CompoundTag large = new CompoundTag();
        large.putString("Status", "minecraft:full");
        byte[] bigPayload = new byte[1280 * 1024];
        for (int i = 0; i < bigPayload.length; i++) {
            bigPayload[i] = (byte) (i * 31 + 17);
        }
        large.putByteArray("blob", bigPayload);
        byte[][] capturedLarge = new byte[1][];
        ZstdCodec.compressNbtTo(large, ZstdCodec.FAST_LEVEL,
                (buf, off, len) -> capturedLarge[0] = Arrays.copyOfRange(buf, off, off + len));
        assertEquals(large, ZstdCodec.readNbt(capturedLarge[0], null, ChunkCodec.MAX_BYTES));

        var rawField = ZstdCodec.class.getDeclaredField("RAW_BUFFER");
        rawField.setAccessible(true);
        @SuppressWarnings("unchecked")
        ThreadLocal<?> rawLocal = (ThreadLocal<?>) rawField.get(null);
        Object rawHolder = rawLocal.get();
        var capacityMethod = rawHolder.getClass().getDeclaredMethod("capacity");
        capacityMethod.setAccessible(true);
        assertTrue(((int) capacityMethod.invoke(rawHolder)) <= 1024 * 1024);

        var dstField = ZstdCodec.class.getDeclaredField("DST_BUFFER");
        dstField.setAccessible(true);
        @SuppressWarnings("unchecked")
        ThreadLocal<byte[]> dstLocal = (ThreadLocal<byte[]>) dstField.get(null);
        assertTrue(dstLocal.get().length <= 1024 * 1024);
    }

    private static byte[] streamWithoutContentSize(byte[] input) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (var zos = new com.github.luben.zstd.ZstdOutputStream(out, 3)) {
            zos.write(input);
        }
        return out.toByteArray();
    }
}
