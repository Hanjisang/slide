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
        var storage = new S3StorageProvider(new FileStorageProvider(root.toString()), false);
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
    @org.junit.jupiter.api.Test
    void separatesAllowedMountsAndRejectsMissingMounts() throws Exception {
        var legacy = root.resolve("online");
        var archive = root.resolve("archive");
        var backup = root.resolve("backup");
        var file = new FileStorageProvider(legacy.toString(), archive.toString(), backup.toString(), false);
        var from = new StorageTarget(5L, "Online", "FILE", null, null, null, "", "", "HOT", true);
        var to = new StorageTarget(7L, "Backup", "FILE", null, null, null, "", "", "BACKUP", true, "BACKUP");
        var unknown = new StorageTarget(8L, "Unknown", "FILE", null, null, null, "", "", "TEST", true, "/tmp");
        var storage = new S3StorageProvider(file, false);
        byte[] bytes = {1, 4, 9};
        storage.upload(from, "report.bin", new java.io.ByteArrayInputStream(bytes), bytes.length, "");
        org.junit.jupiter.api.Assertions.assertEquals(storage.metadata(from, "report.bin"),
                storage.copy(from,"report.bin",to,"report.bin"));
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(backup.resolve("7/report.bin")));
        org.junit.jupiter.api.Assertions.assertThrows(com.medreport.common.BizException.class, () -> storage.exists(unknown,"report.bin"));
        var production = new FileStorageProvider(legacy.toString(), archive.toString(), backup.toString(), true);
        org.junit.jupiter.api.Assertions.assertThrows(com.medreport.common.BizException.class,
                () -> production.upload(to, "missing.bin", new java.io.ByteArrayInputStream(bytes), bytes.length));
        org.junit.jupiter.api.Assertions.assertFalse(java.nio.file.Files.exists(backup.resolve("7/missing.bin")));
    }
}
