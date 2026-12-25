package cn.star.chunksqueeze.codec;

import net.minecraft.nbt.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class HeightmapCodecTest {
    @Test
    void roundTripsWithWorldSurfaceAsBaseAndPreservesOriginal() throws Exception {
        CompoundTag original = new CompoundTag();
        original.putString("Status", "minecraft:full");
        CompoundTag heightmaps = new CompoundTag();
        heightmaps.putLongArray("WORLD_SURFACE", packed(heights(64, 1)));
        heightmaps.putLongArray("MOTION_BLOCKING", packed(heights(64, 1)));
        heightmaps.putLongArray("OCEAN_FLOOR", packed(heights(60, 1)));
        original.put("Heightmaps", heightmaps);

        CompoundTag encoded = HeightmapCodec.encode(original);
        assertNotSame(original, encoded);
        assertTrue(encoded.contains(HeightmapCodec.KEY));
        assertFalse(encoded.contains("Heightmaps"));
        assertTrue(original.contains("Heightmaps"));
        assertFalse(original.contains(HeightmapCodec.KEY));

        CompoundTag decoded = HeightmapCodec.decode(encoded);
        assertEquals(original, decoded);
        assertTrue(encoded.contains(HeightmapCodec.KEY));

        CompoundTag inPlace = encoded.copy();
        CompoundTag restored = HeightmapCodec.decodeInPlace(inPlace);
        assertSame(inPlace, restored);
        assertEquals(original, restored);
        assertFalse(restored.contains(HeightmapCodec.KEY));
    }

    @Test
    void skipsAllConstantHeightmaps() throws Exception {
        CompoundTag original = new CompoundTag();
        CompoundTag heightmaps = new CompoundTag();
        int[] constant = new int[256];
        Arrays.fill(constant, 127);
        heightmaps.putLongArray("WORLD_SURFACE", packed(constant));
        heightmaps.putLongArray("MOTION_BLOCKING", packed(constant));
        original.put("Heightmaps", heightmaps);

        assertSame(original, HeightmapCodec.encode(original));
    }

    @Test
    void preservesInvalidHeightmapEntriesAndDecodesValidOnes() throws Exception {
        CompoundTag original = new CompoundTag();
        CompoundTag heightmaps = new CompoundTag();
        heightmaps.putLongArray("WORLD_SURFACE", packed(heights(50, 2)));
        long[] badPadding = packed(heights(50, 1));
        badPadding[0] |= Long.MIN_VALUE;
        heightmaps.putLongArray("BAD_PAD_0", badPadding);
        long[] badTailPadding = packed(heights(50, 1));
        badTailPadding[36] |= (1L << 36);
        heightmaps.putLongArray("BAD_PAD_36", badTailPadding);
        heightmaps.putLongArray("WRONG_LEN", new long[10]);
        heightmaps.putInt("NOT_ARRAY", 42);
        original.put("Heightmaps", heightmaps);

        CompoundTag encoded = HeightmapCodec.encode(original);
        assertTrue(encoded.contains(HeightmapCodec.KEY));
        CompoundTag remaining = encoded.getCompound("Heightmaps");
        assertFalse(remaining.contains("WORLD_SURFACE"));
        assertTrue(remaining.contains("BAD_PAD_0"));
        assertTrue(remaining.contains("BAD_PAD_36"));
        assertTrue(remaining.contains("WRONG_LEN"));
        assertTrue(remaining.contains("NOT_ARRAY"));

        assertEquals(original, HeightmapCodec.decode(encoded));
        assertEquals(original, HeightmapCodec.decodeInPlace(encoded.copy()));
    }

    @Test
    void rejectsCorruptedCrcConflictingEntryAndPreservesInputOnFailure() throws Exception {
        CompoundTag original = new CompoundTag();
        CompoundTag heightmaps = new CompoundTag();
        heightmaps.putLongArray("WORLD_SURFACE", packed(heights(32, 3)));
        original.put("Heightmaps", heightmaps);

        CompoundTag encoded = HeightmapCodec.encode(original);
        CompoundTag badCrc = encoded.copy();
        CompoundTag marker = badCrc.getCompound(HeightmapCodec.KEY);
        marker.putLong("crc32", marker.getLong("crc32") ^ 1L);
        CompoundTag badCrcSnapshot = badCrc.copy();
        assertThrows(IOException.class, () -> HeightmapCodec.decodeInPlace(badCrc));
        assertEquals(badCrcSnapshot, badCrc);

        CompoundTag conflict = encoded.copy();
        CompoundTag conflictMaps = new CompoundTag();
        conflictMaps.putLongArray("WORLD_SURFACE", new long[37]);
        conflict.put("Heightmaps", conflictMaps);
        CompoundTag conflictSnapshot = conflict.copy();
        assertThrows(IOException.class, () -> HeightmapCodec.decodeInPlace(conflict));
        assertEquals(conflictSnapshot, conflict);

        assertThrows(IOException.class, () -> HeightmapCodec.encode(encoded));
    }

    private static int[] heights(int base, int step) {
        int[] out = new int[256];
        for (int i = 0; i < 256; i++) {
            out[i] = (base + (i % 16) * step + (i / 16)) & 0x1FF;
        }
        return out;
    }

    private static long[] packed(int[] heights) {
        long[] out = new long[37];
        for (int col = 0; col < 256; col++) {
            out[col / 7] |= ((long) heights[col]) << ((col % 7) * 9);
        }
        return out;
    }
}
