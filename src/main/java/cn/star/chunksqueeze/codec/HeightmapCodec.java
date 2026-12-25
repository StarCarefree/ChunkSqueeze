package cn.star.chunksqueeze.codec;

import net.minecraft.nbt.*;

import java.io.*;
import java.util.*;
import java.util.zip.CRC32;

public final class HeightmapCodec {
    public static final String KEY = "chunksqueeze:heightmaps";
    public static final int VERSION = 1;
    public static final int MAGIC = 0x43534831;
    public static final int MAX_PAYLOAD = 256 * 1024;

    private static final int MAX_MAPS = 256;
    private static final int COLUMNS = 256;
    private static final int LONG_ARRAY_LEN = 37;
    private static final int MAX_HEIGHT = 511;
    private static final int MAX_ZIGZAG = MAX_HEIGHT * 2;
    private static final String BASE_NAME = "WORLD_SURFACE";

    private HeightmapCodec() {}

    private record Entry(String name, int[] heights) {}
    private record DecodedMap(String name, long[] data) {}

    public static CompoundTag encode(CompoundTag original) throws IOException {
        if (original.contains(KEY)) throw new IOException("Already encoded or conflicting heightmaps marker");
        if (!original.contains("Heightmaps", Tag.TAG_COMPOUND)) return original;
        CompoundTag heightmaps = original.getCompound("Heightmaps");
        if (heightmaps.isEmpty()) return original;

        List<Entry> entries = new ArrayList<>();
        boolean allConstant = true;
        for (String name : heightmaps.getAllKeys()) {
            if (entries.size() >= MAX_MAPS) break;
            if (name.isEmpty() || !heightmaps.contains(name, Tag.TAG_LONG_ARRAY)) continue;
            if (utfDataBytes(name) > 65535) continue;
            long[] raw = heightmaps.getLongArray(name);
            int[] heights = unpack(raw);
            if (heights == null) continue;
            if (allConstant) {
                int first = heights[0];
                for (int i = 1; i < COLUMNS; i++) {
                    if (heights[i] != first) {
                        allConstant = false;
                        break;
                    }
                }
            }
            entries.add(new Entry(name, heights));
        }
        if (entries.isEmpty() || allConstant) return original;

        entries.sort((a, b) -> {
            if (a.name().equals(BASE_NAME)) return b.name().equals(BASE_NAME) ? 0 : -1;
            if (b.name().equals(BASE_NAME)) return 1;
            return a.name().compareTo(b.name());
        });

        var bytes = new ByteArrayOutputStream(1024);
        var out = new DataOutputStream(bytes);
        out.writeInt(MAGIC);
        IndexCodec.writeVarInt(out, entries.size());
        int[] base = entries.get(0).heights();
        for (int idx = 0; idx < entries.size(); idx++) {
            Entry entry = entries.get(idx);
            out.writeUTF(entry.name());
            int[] heights = entry.heights();
            if (idx == 0) {
                writeZigZag(out, heights[0]);
                for (int i = 1; i < COLUMNS; i++) {
                    writeZigZag(out, heights[i] - heights[i - 1]);
                }
            } else {
                for (int i = 0; i < COLUMNS; i++) {
                    writeZigZag(out, heights[i] - base[i]);
                }
            }
        }
        byte[] payload = bytes.toByteArray();
        if (payload.length > MAX_PAYLOAD) return original;

        CRC32 crc = new CRC32();
        crc.update(payload);
        CompoundTag marker = new CompoundTag();
        marker.putInt("version", VERSION);
        marker.putLong("crc32", crc.getValue());
        marker.putByteArray("payload", payload);

        CompoundTag remaining = new CompoundTag();
        Set<String> encodedNames = new HashSet<>(entries.size() * 2);
        for (Entry entry : entries) encodedNames.add(entry.name());
        for (String key : heightmaps.getAllKeys()) {
            if (!encodedNames.contains(key)) remaining.put(key, heightmaps.get(key));
        }
        CompoundTag copy = ChunkCodec.shell(original);
        if (remaining.isEmpty()) {
            copy.remove("Heightmaps");
        } else {
            copy.put("Heightmaps", remaining);
        }
        copy.put(KEY, marker);
        return copy;
    }

    public static CompoundTag decode(CompoundTag stored) throws IOException {
        return decodeInternal(stored, false);
    }

    public static CompoundTag decodeInPlace(CompoundTag stored) throws IOException {
        return decodeInternal(stored, true);
    }

    private static CompoundTag decodeInternal(CompoundTag stored, boolean inPlace) throws IOException {
        if (!stored.contains(KEY)) return stored;
        if (!stored.contains(KEY, Tag.TAG_COMPOUND)) throw new IOException("Invalid heightmaps marker");
        CompoundTag marker = stored.getCompound(KEY);
        if (!marker.contains("version", Tag.TAG_INT) || marker.getInt("version") != VERSION
                || !marker.getAllKeys().equals(Set.of("version", "crc32", "payload"))) {
            throw new IOException("Unsupported heightmaps envelope");
        }
        if (!marker.contains("crc32", Tag.TAG_LONG) || !marker.contains("payload", Tag.TAG_BYTE_ARRAY)) {
            throw new IOException("Incomplete heightmaps envelope");
        }
        byte[] payload = marker.getByteArray("payload");
        if (payload.length > MAX_PAYLOAD) throw new IOException("Heightmaps payload exceeds limit");
        CRC32 crc = new CRC32();
        crc.update(payload);
        if (crc.getValue() != marker.getLong("crc32")) throw new IOException("Heightmaps checksum mismatch");

        boolean hasHeightmaps = stored.contains("Heightmaps");
        if (hasHeightmaps && !stored.contains("Heightmaps", Tag.TAG_COMPOUND)) {
            throw new IOException("Conflicting Heightmaps tag type");
        }
        CompoundTag existing = hasHeightmaps ? stored.getCompound("Heightmaps") : null;

        var in = new DataInputStream(new ByteArrayInputStream(payload));
        if (in.readInt() != MAGIC) throw new IOException("Invalid heightmaps payload magic");
        int count = IndexCodec.bounded(in, MAX_MAPS, "heightmap count");
        if (count == 0) throw new IOException("Empty heightmaps payload");

        long expandedBytes = NbtSize.rootWithout(stored, KEY, ChunkCodec.MAX_BYTES);
        if (!hasHeightmaps) {
            expandedBytes += 14;
            if (expandedBytes > ChunkCodec.MAX_BYTES) throw new IOException("Restored chunk exceeds limit");
        }

        Set<String> seen = new HashSet<>(count * 2);
        List<DecodedMap> maps = new ArrayList<>(count);
        int[] base = null;
        for (int idx = 0; idx < count; idx++) {
            String name = in.readUTF();
            if (name.isEmpty()) throw new IOException("Empty heightmap name");
            if (!seen.add(name)) throw new IOException("Duplicate heightmap name: " + name);
            if (existing != null && existing.contains(name)) {
                throw new IOException("Conflicting heightmap entry: " + name);
            }
            expandedBytes += 301L + (2L + utfDataBytes(name));
            if (expandedBytes > ChunkCodec.MAX_BYTES) throw new IOException("Restored chunk exceeds limit");

            int[] heights = new int[COLUMNS];
            if (idx == 0) {
                int current = 0;
                for (int i = 0; i < COLUMNS; i++) {
                    current += readZigZag(in);
                    if (current < 0 || current > MAX_HEIGHT) throw new IOException("Heightmap value out of range");
                    heights[i] = current;
                }
                base = heights;
            } else {
                for (int i = 0; i < COLUMNS; i++) {
                    int value = base[i] + readZigZag(in);
                    if (value < 0 || value > MAX_HEIGHT) throw new IOException("Heightmap value out of range");
                    heights[i] = value;
                }
            }
            maps.add(new DecodedMap(name, pack(heights)));
        }
        if (in.available() != 0) throw new IOException("Trailing heightmaps payload data");

        CompoundTag restored;
        if (inPlace) {
            stored.remove(KEY);
            restored = stored;
        } else {
            restored = new CompoundTag();
            for (String key : stored.getAllKeys()) {
                if (!KEY.equals(key)) restored.put(key, stored.get(key).copy());
            }
        }
        CompoundTag target;
        if (hasHeightmaps) {
            target = restored.getCompound("Heightmaps");
        } else {
            target = new CompoundTag();
            restored.put("Heightmaps", target);
        }
        for (DecodedMap map : maps) target.putLongArray(map.name(), map.data());
        return restored;
    }

    private static int[] unpack(long[] raw) {
        if (raw.length != LONG_ARRAY_LEN) return null;
        for (int i = 0; i < 36; i++) {
            if ((raw[i] >>> 63) != 0L) return null;
        }
        if ((raw[36] >>> 36) != 0L) return null;
        int[] heights = new int[COLUMNS];
        for (int col = 0; col < COLUMNS; col++) {
            heights[col] = (int) ((raw[col / 7] >>> ((col % 7) * 9)) & 0x1FFL);
        }
        return heights;
    }

    private static long[] pack(int[] heights) {
        long[] out = new long[LONG_ARRAY_LEN];
        for (int col = 0; col < COLUMNS; col++) {
            out[col / 7] |= ((long) heights[col]) << ((col % 7) * 9);
        }
        return out;
    }

    private static void writeZigZag(DataOutput out, int delta) throws IOException {
        IndexCodec.writeVarInt(out, (delta << 1) ^ (delta >> 31));
    }

    private static int readZigZag(DataInput in) throws IOException {
        int u = IndexCodec.bounded(in, MAX_ZIGZAG, "heightmap delta");
        return (u >>> 1) ^ -(u & 1);
    }

    private static int utfDataBytes(String text) {
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            bytes += c >= 1 && c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
        }
        return bytes;
    }
}
