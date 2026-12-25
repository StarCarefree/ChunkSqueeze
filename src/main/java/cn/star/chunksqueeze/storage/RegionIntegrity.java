package cn.star.chunksqueeze.storage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;

public final class RegionIntegrity {
    private RegionIntegrity() {}

    public static void validateHeader(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var file = new RandomAccessFile(path.toFile(), "r")) {
            long size = file.length();
            if (size == 0) return;
            if (size < 8192) throw new IOException("Truncated region header: " + path);
            long availableSectors = (size + 4095) / 4096;
            var spans = new ArrayList<long[]>();
            for (int slot = 0; slot < 1024; slot++) {
                file.seek(slot * 4L);
                int location = file.readInt();
                if (location == 0) continue;
                long offset = Integer.toUnsignedLong(location >>> 8);
                long count = location & 255;
                if (offset < 2 || count == 0 || offset + count > availableSectors
                        || offset * 4096 + 5 > size) {
                    throw new IOException("Invalid region location at slot " + slot + ": " + path);
                }
                if (count == 255) {
                    // 兼容 Spigot/Arclight 超过 1 MiB 的 255 扇区扩展长度。
                    file.seek(offset * 4096);
                    int realLen = file.readInt();
                    int flags = file.readUnsignedByte();
                    if ((flags & 128) == 0 && realLen > 255 * 4096 - 4
                            && realLen <= CompactRegion.MAX_PAYLOAD
                            && offset * 4096 + 4L + realLen <= size) {
                        count = (realLen + 4L + 4095L) / 4096L;
                    }
                }
                spans.add(new long[]{offset, offset + count});
            }
            spans.sort(Comparator.comparingLong(span -> span[0]));
            long previousEnd = 2;
            for (long[] span : spans) {
                if (span[0] < previousEnd) throw new IOException("Overlapping region sectors: " + path);
                previousEnd = span[1];
            }
        }
    }
}
