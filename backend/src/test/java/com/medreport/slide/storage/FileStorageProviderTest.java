package com.medreport.slide.storage;

import com.medreport.common.BizException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class FileStorageProviderTest {
    @TempDir Path root;
    private StorageTarget target(long id, String type) {
        return new StorageTarget(id, "test", type, null, null, null, "", "", "HOT", true);
    }

    @Test void copiesAndVerifiesContentAndRejectsLegacyWrites() throws Exception {
        var storage = new S3StorageProvider(new FileStorageProvider(root.toString()));
        var source = target(1, "FILE");
        var destination = target(2, "FILE");
        byte[] bytes = {1, 2, 3};
        storage.upload(source, "reports/item", new ByteArrayInputStream(bytes), 3, null);
        assertEquals(storage.metadata(source, "reports/item"), storage.copy(source, "reports/item", destination, "archived/item"));
        try (var file = storage.read(destination, "archived/item")) { assertArrayEquals(bytes, file.readAllBytes()); }
        assertThrows(BizException.class, () -> storage.upload(target(3, "S3"), "item", new ByteArrayInputStream(bytes), 3, null));
        assertThrows(BizException.class, () -> storage.upload(source, "../item", new ByteArrayInputStream(bytes), 3, null));
        assertThrows(BizException.class, () -> storage.upload(source, "reports/item", new ByteArrayInputStream(new byte[]{4}), 3, null));
        try (var file = storage.read(source, "reports/item")) { assertArrayEquals(bytes, file.readAllBytes()); }
    }
}
