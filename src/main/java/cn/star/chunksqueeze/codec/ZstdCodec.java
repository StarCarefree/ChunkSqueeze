package cn.star.chunksqueeze.codec;

import cn.star.chunksqueeze.compat.NbtAccounter;
import cn.star.chunksqueeze.compat.NbtAccounterException;
import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDecompressCtx;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.util.Arrays;

public final class ZstdCodec {
    public static final int FAST_LEVEL = 3;
    public static final int COMPACT_LEVEL = 15;
    private static final int HEIGHTMAP_MIN_SAVING = 32;
    private static final int INITIAL_BUFFER_BYTES = 64 * 1024;
    private static final int MAX_RETAINED_BUFFER_BYTES = 1024 * 1024;
    private static final int ZSTD_MAGIC = 0xFD2FB528;
    private static final long CONTENTSIZE_UNKNOWN = -1L;
    private static final long CONTENTSIZE_ERROR = -2L;

    // zstd-jni 的 Ctx 无 Cleaner/finalize，线程退出后须靠 Cleaner 释放原生内存。
    private static final Cleaner CLEANER = Cleaner.create();
    private static final ThreadLocal<CompressHolder> RAW_COMPRESS_CTX = ThreadLocal.withInitial(CompressHolder::new);
    private static final ThreadLocal<CompressHolder> DICT_COMPRESS_CTX = ThreadLocal.withInitial(CompressHolder::new);
    private static final ThreadLocal<DecompressHolder> RAW_DECOMPRESS_CTX = ThreadLocal.withInitial(DecompressHolder::new);
    private static final ThreadLocal<DecompressHolder> DICT_DECOMPRESS_CTX = ThreadLocal.withInitial(DecompressHolder::new);
    private static final ThreadLocal<ExposedByteArrayOutputStream> RAW_BUFFER =
            ThreadLocal.withInitial(() -> new ExposedByteArrayOutputStream(INITIAL_BUFFER_BYTES));
    private static final ThreadLocal<byte[]> DST_BUFFER =
            ThreadLocal.withInitial(() -> new byte[INITIAL_BUFFER_BYTES]);

    @FunctionalInterface
    public interface SliceConsumer {
        void accept(byte[] buffer, int offset, int length) throws IOException;
    }

    private static final class ExposedByteArrayOutputStream extends ByteArrayOutputStream {
        final DataOutputStream dataOut = new DataOutputStream(this);

        ExposedByteArrayOutputStream(int size) {
            super(size);
        }

        byte[] buffer() {
            return buf;
        }

        int capacity() {
            return buf.length;
        }
    }

    private static final class CompressHolder {
        final ZstdCompressCtx ctx = new ZstdCompressCtx();

        CompressHolder() {
            ZstdCompressCtx handle = this.ctx;
            CLEANER.register(this, handle::close);
        }
    }

    private static final class DecompressHolder {
        final ZstdDecompressCtx ctx = new ZstdDecompressCtx();

        DecompressHolder() {
            ZstdDecompressCtx handle = this.ctx;
            CLEANER.register(this, handle::close);
        }
    }

    private ZstdCodec() {}

    public record FastEncodeResult(byte[] payload, boolean usedHeightmaps, int rawNbtBytes) {}

    public static void verifyNativeAvailable() {
        byte[] sample = new byte[16];
        byte[] compressed = compress(sample, FAST_LEVEL);
        if (compressed == null || compressed.length == 0) {
            throw new IllegalStateException("Zstd native self-check returned empty output");
        }
    }

    public static byte[] compress(byte[] raw, int level) {
        ZstdCompressCtx ctx = RAW_COMPRESS_CTX.get().ctx;
        ctx.reset();
        ctx.setLevel(level);
        ctx.setChecksum(true);
        ctx.setContentSize(true);
        return ctx.compress(raw);
    }

    public static byte[] compress(byte[] raw, ZstdDictCompress dict) {
        if (dict == null) return compress(raw, COMPACT_LEVEL);
        ZstdCompressCtx ctx = DICT_COMPRESS_CTX.get().ctx;
        try {
            ctx.reset();
            ctx.loadDict(dict);
            ctx.setChecksum(true);
            ctx.setContentSize(true);
            return ctx.compress(raw);
        } finally {
            ctx.reset();
        }
    }

    public static byte[] compressNbt(CompoundTag tag, int level) throws IOException {
        ExposedByteArrayOutputStream raw = RAW_BUFFER.get();
        byte[] dst = DST_BUFFER.get();
        try {
            raw.reset();
            NbtIo.write(tag, raw.dataOut);
            int rawSize = raw.size();
            dst = ensureDstCapacity(dst, rawSize);
            ZstdCompressCtx ctx = RAW_COMPRESS_CTX.get().ctx;
            ctx.reset();
            ctx.setLevel(level);
            ctx.setChecksum(true);
            ctx.setContentSize(true);
            int written = ctx.compressByteArray(dst, 0, dst.length, raw.buffer(), 0, rawSize);
            return Arrays.copyOf(dst, written);
        } finally {
            releaseOversizedBuffers(raw, dst);
        }
    }

    public static byte[] compressNbt(CompoundTag tag, ZstdDictCompress dict) throws IOException {
        if (dict == null) return compressNbt(tag, COMPACT_LEVEL);
        ExposedByteArrayOutputStream raw = RAW_BUFFER.get();
        byte[] dst = DST_BUFFER.get();
        try {
            raw.reset();
            NbtIo.write(tag, raw.dataOut);
            int rawSize = raw.size();
            dst = ensureDstCapacity(dst, rawSize);
            ZstdCompressCtx ctx = DICT_COMPRESS_CTX.get().ctx;
            int written;
            try {
                ctx.reset();
                ctx.loadDict(dict);
                ctx.setChecksum(true);
                ctx.setContentSize(true);
                written = ctx.compressByteArray(dst, 0, dst.length, raw.buffer(), 0, rawSize);
            } finally {
                ctx.reset();
            }
            return Arrays.copyOf(dst, written);
        } finally {
            releaseOversizedBuffers(raw, dst);
        }
    }

    // consumer 回调期间缓冲仍被本线程占用，不可在回调内重入 compressNbt/compressNbtTo。
    public static void compressNbtTo(CompoundTag tag, int level, SliceConsumer consumer) throws IOException {
        ExposedByteArrayOutputStream raw = RAW_BUFFER.get();
        byte[] dst = DST_BUFFER.get();
        try {
            raw.reset();
            NbtIo.write(tag, raw.dataOut);
            int rawSize = raw.size();
            dst = ensureDstCapacity(dst, rawSize);
            ZstdCompressCtx ctx = RAW_COMPRESS_CTX.get().ctx;
            ctx.reset();
            ctx.setLevel(level);
            ctx.setChecksum(true);
            ctx.setContentSize(true);
            int written = ctx.compressByteArray(dst, 0, dst.length, raw.buffer(), 0, rawSize);
            consumer.accept(dst, 0, written);
        } finally {
            releaseOversizedBuffers(raw, dst);
        }
    }

    private static byte[] ensureDstCapacity(byte[] dst, int rawSize) throws IOException {
        long bound = Zstd.compressBound(rawSize);
        if (bound < 0 || bound > Integer.MAX_VALUE) {
            throw new IOException("Zstd compressBound exceeds limit: " + bound);
        }
        return dst.length >= bound ? dst : new byte[(int) bound];
    }

    private static void releaseOversizedBuffers(ExposedByteArrayOutputStream raw, byte[] dst) {
        if (raw.capacity() > MAX_RETAINED_BUFFER_BYTES) {
            RAW_BUFFER.remove();
        } else {
            raw.reset();
        }
        if (dst.length > MAX_RETAINED_BUFFER_BYTES) {
            DST_BUFFER.remove();
        } else {
            DST_BUFFER.set(dst);
        }
    }

    public static long frameContentSize(byte[] payload) {
        if (payload == null || payload.length == 0) return CONTENTSIZE_ERROR;
        try {
            return Zstd.getFrameContentSize(payload);
        } catch (ZstdException ex) {
            return CONTENTSIZE_ERROR;
        }
    }

    public static byte[] decompress(byte[] payload, ZstdDictionary dictionary, int maxBytes) throws IOException {
        if (payload == null || payload.length == 0) throw new IOException("Empty Zstd payload");
        if (maxBytes < 0) throw new IllegalArgumentException("Negative maxBytes: " + maxBytes);

        // 按 RFC 8878 精确校验单帧边界，拒绝尾部多余字节与拼接多帧（含空帧）。
        validateSingleFrame(payload);

        long contentSize;
        try {
            contentSize = Zstd.getFrameContentSize(payload);
        } catch (ZstdException ex) {
            throw new IOException("Invalid Zstd frame header: " + ex.getMessage(), ex);
        }
        if (contentSize == CONTENTSIZE_UNKNOWN || contentSize == CONTENTSIZE_ERROR || contentSize < 0) {
            throw new IOException("Zstd frame missing bounded content size");
        }
        if (contentSize > maxBytes) {
            throw new IOException("Zstd decompressed size exceeds limit");
        }

        long frameDictId = Integer.toUnsignedLong((int) Zstd.getDictIdFromFrame(payload));
        byte[] dst = new byte[(int) contentSize];
        long written;
        try {
            if (dictionary == null) {
                if (frameDictId != 0) throw new IOException("Unexpected Zstd dictionary ID in frame");
                ZstdDecompressCtx ctx = RAW_DECOMPRESS_CTX.get().ctx;
                ctx.reset();
                written = ctx.decompress(dst, payload);
            } else {
                dictionary.retain();
                ZstdDecompressCtx ctx = DICT_DECOMPRESS_CTX.get().ctx;
                try {
                    if (frameDictId != dictionary.dictId()) {
                        throw new IOException("Zstd dictionary ID mismatch");
                    }
                    ctx.reset();
                    ctx.loadDict(dictionary.decompressDict());
                    written = ctx.decompress(dst, payload);
                } finally {
                    try {
                        ctx.reset();
                    } finally {
                        dictionary.release();
                    }
                }
            }
        } catch (ZstdException ex) {
            throw new IOException("Zstd decompression failed: " + ex.getMessage(), ex);
        }
        if (Zstd.isError(written) || written != contentSize) {
            throw new IOException("Zstd decompression failed: " + Zstd.getErrorName(written));
        }
        return dst;
    }

    private static void validateSingleFrame(byte[] src) throws IOException {
        if (src.length < 5) throw new IOException("Truncated Zstd frame");
        int magic = (src[0] & 0xFF)
                | ((src[1] & 0xFF) << 8)
                | ((src[2] & 0xFF) << 16)
                | ((src[3] & 0xFF) << 24);
        if (magic != ZSTD_MAGIC) throw new IOException("Invalid Zstd frame magic");
        int fhd = src[4] & 0xFF;
        if (((fhd >>> 3) & 1) != 0) throw new IOException("Invalid Zstd frame reserved bit");
        int fcsFlag = (fhd >>> 6) & 3;
        int singleSegment = (fhd >>> 5) & 1;
        int hasChecksum = (fhd >>> 2) & 1;
        int dictIdFlag = fhd & 3;
        int pos = 5;
        if (singleSegment == 0) pos += 1;
        pos += switch (dictIdFlag) {
            case 0 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            default -> 4;
        };
        pos += switch (fcsFlag) {
            case 0 -> singleSegment;
            case 1 -> 2;
            case 2 -> 4;
            default -> 8;
        };
        if (pos > src.length) throw new IOException("Truncated Zstd frame header");
        while (true) {
            if (pos > src.length - 3) throw new IOException("Truncated Zstd block header");
            int blockHeader = (src[pos] & 0xFF)
                    | ((src[pos + 1] & 0xFF) << 8)
                    | ((src[pos + 2] & 0xFF) << 16);
            pos += 3;
            boolean lastBlock = (blockHeader & 1) != 0;
            int blockType = (blockHeader >>> 1) & 3;
            if (blockType == 3) throw new IOException("Invalid Zstd block type");
            int blockSize = blockHeader >>> 3;
            int payloadLen = blockType == 1 ? 1 : blockSize;
            if (payloadLen > src.length - pos) throw new IOException("Truncated Zstd block payload");
            pos += payloadLen;
            if (lastBlock) break;
        }
        if (hasChecksum != 0) {
            if (pos > src.length - 4) throw new IOException("Truncated Zstd frame checksum");
            pos += 4;
        }
        if (pos != src.length) throw new IOException("Trailing bytes or concatenated Zstd frame");
    }

    public static CompoundTag readNbt(byte[] payload, ZstdDictionary dictionary, int maxBytes) throws IOException {
        byte[] raw = decompress(payload, dictionary, maxBytes);
        var in = new DataInputStream(new ByteArrayInputStream(raw));
        CompoundTag tag;
        try {
            tag = NbtIo.read(in, NbtAccounter.create(maxBytes));
        } catch (RuntimeException ex) {
            throw NbtAccounterException.normalize(ex);
        }
        if (in.available() != 0) throw new IOException("Trailing bytes after Zstd NBT payload");
        return tag;
    }

    public static FastEncodeResult encodeCompact(CompoundTag original, ZstdDictCompress fastDict,
                                                 ZstdDictCompress compactDict) throws IOException {
        if (original.contains(HeightmapCodec.KEY)) {
            throw new IOException("Already encoded or conflicting heightmaps marker");
        }
        byte[] rawNbt = ChunkCodec.serialize(original);
        CompoundTag hmTag = HeightmapCodec.encode(original);
        if (hmTag == original) {
            byte[] payload = compactDict != null ? compress(rawNbt, compactDict) : compress(rawNbt, COMPACT_LEVEL);
            return new FastEncodeResult(payload, false, rawNbt.length);
        }
        byte[] hmNbt = ChunkCodec.serialize(hmTag);
        int rawFast = (fastDict != null ? compress(rawNbt, fastDict) : compress(rawNbt, FAST_LEVEL)).length;
        int hmFast = (fastDict != null ? compress(hmNbt, fastDict) : compress(hmNbt, FAST_LEVEL)).length;
        boolean useHeightmaps = hmFast + HEIGHTMAP_MIN_SAVING <= rawFast;
        byte[] chosen = useHeightmaps ? hmNbt : rawNbt;
        byte[] payload = compactDict != null ? compress(chosen, compactDict) : compress(chosen, COMPACT_LEVEL);
        return new FastEncodeResult(payload, useHeightmaps, rawNbt.length);
    }
}
