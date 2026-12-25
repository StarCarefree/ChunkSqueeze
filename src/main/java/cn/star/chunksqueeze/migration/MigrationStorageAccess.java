package cn.star.chunksqueeze.migration;

import java.io.IOException;
import java.nio.file.Path;

public interface MigrationStorageAccess {
    Path chunksqueeze$migrationFolder();
    default boolean chunksqueeze$isChunkStorage() { return true; }
    void chunksqueeze$closeRegionForMigration(int regionX, int regionZ) throws IOException;
}
