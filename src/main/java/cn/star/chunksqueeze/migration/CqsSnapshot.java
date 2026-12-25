package cn.star.chunksqueeze.migration;

import cn.star.chunksqueeze.storage.CompactRegion;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.CRC32;

public final class CqsSnapshot {
    public static final long MAX_TOTAL_BYTES = 256L * 1024 * 1024;
    public static final int ZSTD_DICT_MIN_CHUNKS = 16;

    public enum UpgradeKind { UP_TO_DATE, FORMAT_UPGRADE, REOPTIMIZE }
    public record Chunk(int slot, byte[] payload, int codec, int timestamp) {}

    private final Path folder;
    private final int regionX, regionZ;
    private final int version;
    private final int dictionaryCodec;
    private final UUID regionId;
    private final byte[] dictionary;
    private final byte[] fingerprint;
    private final long sourceBytes;
    private final int[] timestamps;
    private final List<Chunk> chunks;
    private final UpgradeKind upgradeKind;

    private CqsSnapshot(Path folder, int regionX, int regionZ, int version, int dictionaryCodec,
                        UUID regionId, byte[] dictionary, byte[] fingerprint, long sourceBytes,
                        int[] timestamps, List<Chunk> chunks, UpgradeKind upgradeKind) {
        this.folder = folder;
        this.regionX = regionX;
        this.regionZ = regionZ;
        this.version = version;
        this.dictionaryCodec = dictionaryCodec;
        this.regionId = regionId;
        this.dictionary = dictionary;
        this.fingerprint = fingerprint;
        this.sourceBytes = sourceBytes;
        this.timestamps = timestamps;
        this.chunks = chunks;
        this.upgradeKind = upgradeKind;
    }

    public Path folder() { return folder; }
    public int regionX() { return regionX; }
    public int regionZ() { return regionZ; }
    public int version() { return version; }
    public int dictionaryCodec() { return dictionaryCodec; }
    public UUID regionId() { return regionId; }
    public byte[] dictionary() { return dictionary == null ? null : dictionary.clone(); }
    public byte[] fingerprint() { return fingerprint.clone(); }
    public long sourceBytes() { return sourceBytes; }
    public int[] timestamps() { return timestamps.clone(); }
    public List<Chunk> chunks() { return chunks; }
    public UpgradeKind upgradeKind() { return upgradeKind; }
    public boolean needsUpgrade() { return upgradeKind != UpgradeKind.UP_TO_DATE; }
    public boolean requiresFormatUpgrade() { return upgradeKind == UpgradeKind.FORMAT_UPGRADE; }

    public static CqsSnapshot capture(Path folder, int rx, int rz) throws IOException {
        Path normalized = folder.toAbsolutePath().normalize();
        McaSnapshot.checkPath(normalized);
        Path cqs = normalized.resolve("r." + rx + "." + rz + ".cqs");
        Path owner = CompactRegion.ownerPath(cqs);
        Path mca = normalized.resolve("r." + rx + "." + rz + ".mca");
        McaSnapshot.requireFile(cqs);
        McaSnapshot.requireFile(owner);
        if (McaSnapshot.exists(mca)) throw new IOException("Ambiguous MCA and compact region: " + cqs);

        UUID id;
        int version;
        int dictCodec;
        byte[] dictBytes;
        int[] timestamps = new int[1024];
        List<Chunk> chunks = new ArrayList<>();
        boolean hasLegacyCodec = false;
        boolean hasNonDictZstdCodec = false;
        long totalPayload = 0;

        try (CompactRegion region = CompactRegion.open(cqs, rx, rz, false)) {
            id = region.identity();
            version = region.version();
            dictCodec = region.dictionaryCodec();
            dictBytes = region.dictionary();
            for (int slot = 0; slot < 1024; slot++) {
                timestamps[slot] = region.timestamp(slot);
                CompactRegion.Record record = region.read(slot);
                if (record == null) continue;
                totalPayload += record.payload().length;
                if (totalPayload > MAX_TOTAL_BYTES) {
                    throw new IOException("Compact region exceeds upgrade snapshot quota: " + cqs);
                }
                int codec = record.codec();
                if (codec <= 5) hasLegacyCodec = true;
                else if (codec == CompactRegion.CODEC_ZSTD) hasNonDictZstdCodec = true;
                chunks.add(new Chunk(slot, record.payload(), codec, record.timestamp()));
            }
        }

        // 先释放 CompactRegion 的排他 ownerLock 再流式读取，避免 Windows 文件锁冲突。
        byte[] fp = fingerprint(cqs, owner);
        long bytes = Files.size(cqs) + Files.size(owner);
        UpgradeKind kind;
        if (version < CompactRegion.LATEST_VERSION
                || dictCodec == CompactRegion.DICT_CODEC_STATES
                || hasLegacyCodec) {
            kind = UpgradeKind.FORMAT_UPGRADE;
        } else if (chunks.size() >= ZSTD_DICT_MIN_CHUNKS
                && (dictCodec != CompactRegion.DICT_CODEC_ZSTD || hasNonDictZstdCodec)) {
            kind = UpgradeKind.REOPTIMIZE;
        } else {
            kind = UpgradeKind.UP_TO_DATE;
        }
        return new CqsSnapshot(normalized, rx, rz, version, dictCodec, id, dictBytes, fp, bytes,
                timestamps, Collections.unmodifiableList(chunks), kind);
    }

    static byte[] fingerprint(Path cqs, Path owner) throws IOException {
        McaSnapshot.requireFile(owner);
        McaSnapshot.requireFile(cqs);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        byte[] buf = new byte[65536];
        for (Path file : List.of(owner, cqs)) {
            try (InputStream in = Files.newInputStream(file)) {
                int read;
                while ((read = in.read(buf)) > 0) digest.update(buf, 0, read);
            }
        }
        return digest.digest();
    }

    static UUID readIdentityUuid(Path file, byte[] expectedMagic, int rx, int rz, boolean header) throws IOException {
        McaSnapshot.requireFile(file);
        if (Files.size(file) < CompactRegion.PAGE_BYTES) throw new IOException("Truncated compact identity page: " + file);
        byte[] page = new byte[CompactRegion.PAGE_BYTES];
        try (InputStream in = Files.newInputStream(file)) {
            int pos = 0;
            while (pos < page.length) {
                int read = in.read(page, pos, page.length - pos);
                if (read <= 0) throw new IOException("Truncated compact identity page: " + file);
                pos += read;
            }
        }
        CRC32 crc = new CRC32();
        crc.update(page, 0, 40);
        crc.update(page, 44, page.length - 44);
        ByteBuffer input = ByteBuffer.wrap(page).order(ByteOrder.BIG_ENDIAN);
        byte[] magic = new byte[8];
        input.get(magic);
        int formatVersion = input.getInt();
        int fileX = input.getInt();
        int fileZ = input.getInt();
        int unit = input.getInt();
        UUID uuid = new UUID(input.getLong(), input.getLong());
        int storedCrc = input.getInt();
        boolean versionOk = header
                ? (formatVersion >= 1 && formatVersion <= CompactRegion.LATEST_VERSION)
                : formatVersion == 1;
        int expectedUnit = header ? (formatVersion == 3 ? CompactRegion.V3_UNIT : CompactRegion.PAGE_BYTES)
                : CompactRegion.PAGE_BYTES;
        if (!Arrays.equals(magic, expectedMagic) || !versionOk || fileX != rx || fileZ != rz
                || unit != expectedUnit || storedCrc != (int) crc.getValue()) {
            throw new IOException("Invalid compact identity page: " + file);
        }
        for (int i = 44; i < page.length; i++) {
            if (page[i] != 0) throw new IOException("Nonzero reserved bytes in identity page: " + file);
        }
        return uuid;
    }
}
