package cn.star.chunksqueeze.codec;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import com.github.luben.zstd.ZstdDictTrainer;
import com.github.luben.zstd.ZstdException;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public final class ZstdDictionary implements AutoCloseable {
    public static final int DEFAULT_DICT_BYTES = 65536;
    public static final int MAX_RAW_DICT_BYTES = 256 * 1024;
    public static final int MAX_COMPRESSED_DICT_BYTES = 512 * 1024;

    private static final int MIN_RAW_DICT_BYTES = 1024;
    private static final int ZSTD_DICT_MAGIC = 0xEC30A437;

    private final byte[] raw;
    private final byte[] compressed;
    private final long dictId;
    private final ZstdDictDecompress decompressDict;
    // refCount 保护只读 ZstdDictDecompress 原生句柄免于并发释放。
    private final AtomicInteger refCount = new AtomicInteger(1);

    private ZstdDictionary(byte[] raw, byte[] compressed, long dictId) {
        this.raw = raw;
        this.compressed = compressed;
        this.dictId = dictId;
        this.decompressDict = new ZstdDictDecompress(raw);
    }

    public static ZstdDictionary fromRaw(byte[] raw) throws IOException {
        if (raw == null) throw new IOException("Null Zstd dictionary");
        byte[] copy = raw.clone();
        long id = validateRaw(copy);
        byte[] compressed = ZstdCodec.compress(copy, ZstdCodec.COMPACT_LEVEL);
        if (compressed.length > MAX_COMPRESSED_DICT_BYTES) {
            throw new IOException("Compressed Zstd dictionary exceeds limit");
        }
        return new ZstdDictionary(copy, compressed, id);
    }

    public static ZstdDictionary fromCompressed(byte[] compressed) throws IOException {
        if (compressed == null || compressed.length == 0) {
            throw new IOException("Empty compressed Zstd dictionary");
        }
        if (compressed.length > MAX_COMPRESSED_DICT_BYTES) {
            throw new IOException("Compressed Zstd dictionary exceeds limit");
        }
        byte[] raw = ZstdCodec.decompress(compressed, null, MAX_RAW_DICT_BYTES);
        long id = validateRaw(raw);
        return new ZstdDictionary(raw, compressed.clone(), id);
    }

    public static ZstdDictionary train(List<byte[]> samples, int dictSize) throws IOException {
        if (dictSize < MIN_RAW_DICT_BYTES || dictSize > MAX_RAW_DICT_BYTES) {
            throw new IllegalArgumentException("Invalid Zstd dictionary size: " + dictSize);
        }
        if (samples == null || samples.isEmpty()) return null;
        long totalBytes = 0;
        int usable = 0;
        for (byte[] sample : samples) {
            if (sample == null || sample.length == 0) continue;
            totalBytes += sample.length;
            usable++;
        }
        if (usable == 0 || totalBytes < dictSize) return null;
        if (totalBytes > Integer.MAX_VALUE) throw new IOException("Zstd training corpus too large");

        ZstdDictTrainer trainer = new ZstdDictTrainer((int) totalBytes, dictSize);
        int added = 0;
        for (byte[] sample : samples) {
            if (sample == null || sample.length == 0) continue;
            if (trainer.addSample(sample)) added++;
        }
        if (added == 0) return null;
        byte[] raw;
        try {
            raw = trainer.trainSamples();
        } catch (ZstdException ex) {
            return null;
        }
        if (raw == null || raw.length < MIN_RAW_DICT_BYTES) return null;
        return fromRaw(raw);
    }

    private static long validateRaw(byte[] raw) throws IOException {
        if (raw.length < MIN_RAW_DICT_BYTES || raw.length > MAX_RAW_DICT_BYTES) {
            throw new IOException("Invalid raw Zstd dictionary size: " + raw.length);
        }
        int magic = (raw[0] & 0xFF)
                | ((raw[1] & 0xFF) << 8)
                | ((raw[2] & 0xFF) << 16)
                | ((raw[3] & 0xFF) << 24);
        if (magic != ZSTD_DICT_MAGIC) {
            throw new IOException("Invalid Zstd dictionary magic");
        }
        long id = Integer.toUnsignedLong((int) Zstd.getDictIdFromDict(raw));
        if (id == 0) throw new IOException("Zstd dictionary has zero dict ID");
        return id;
    }

    public byte[] compressed() {
        return compressed.clone();
    }

    public long dictId() {
        return dictId;
    }

    public ZstdDictCompress newCompressor(int level) {
        if (refCount.get() <= 0) throw new IllegalStateException("ZstdDictionary is closed");
        return new ZstdDictCompress(raw, level);
    }

    public byte[] decompress(byte[] payload, int maxBytes) throws IOException {
        return ZstdCodec.decompress(payload, this, maxBytes);
    }

    ZstdDictDecompress decompressDict() {
        if (refCount.get() <= 0) throw new IllegalStateException("ZstdDictionary is closed");
        return decompressDict;
    }

    public ZstdDictionary retain() {
        while (true) {
            int current = refCount.get();
            if (current <= 0) throw new IllegalStateException("ZstdDictionary is closed");
            if (refCount.compareAndSet(current, current + 1)) return this;
        }
    }

    public void release() {
        while (true) {
            int current = refCount.get();
            if (current <= 0) return;
            if (refCount.compareAndSet(current, current - 1)) {
                if (current == 1) decompressDict.close();
                return;
            }
        }
    }

    @Override
    public void close() {
        release();
    }
}
