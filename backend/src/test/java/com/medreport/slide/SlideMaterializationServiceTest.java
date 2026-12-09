package com.medreport.slide;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medreport.slide.storage.StorageProvider;
import com.medreport.slide.storage.StorageTarget;
import com.medreport.slide.storage.StorageTargetService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SlideMaterializationServiceTest {
    @TempDir
    Path temporary;

    @Test
    void concurrentEnsureDownloadsOnceAndPublishesStandardSource() throws Exception {
        byte[] content = "complete-slide".getBytes();
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content));
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        StorageTargetService targets = mock(StorageTargetService.class);
        StorageProvider storage = mock(StorageProvider.class);
        StorageTarget target = new StorageTarget(7, "hot", "S3", "http://storage", "access", "secret",
                "slides", "pathology", "HOT", true);
        when(jdbc.queryForList("SELECT id,storage_target_id,object_key,file_extension,file_size,md5 FROM slide_file WHERE id=? AND deleted=0", 42L))
                .thenReturn(List.of(Map.of("id", 42L, "storage_target_id", 7L, "object_key", "object/key",
                        "file_extension", "kfb", "file_size", (long) content.length, "md5", md5)));
        when(targets.find(7L)).thenReturn(target);
        when(storage.read(target, "object/key")).thenAnswer(ignored -> new ByteArrayInputStream(content));
        SlideMaterializationService service = new SlideMaterializationService(jdbc, targets, storage, new ObjectMapper(),
                temporary.resolve("slides").toString(), temporary.resolve("ingress").toString());

        CompletableFuture<Path> first = CompletableFuture.supplyAsync(() -> service.ensureMaterialized(42));
        CompletableFuture<Path> second = CompletableFuture.supplyAsync(() -> service.ensureMaterialized(42));
        Path source = first.get();
        assertEquals(source, second.get());

        assertEquals("source.kfb", source.getFileName().toString());
        assertArrayEquals(content, Files.readAllBytes(source));
        assertTrue(Files.isRegularFile(source.getParent().resolve("manifest.json")));
        verify(storage, times(1)).read(target, "object/key");

        Files.write(source, "corrupted-data".getBytes());
        assertArrayEquals(content, Files.readAllBytes(service.ensureMaterialized(42)));
        verify(storage, times(2)).read(target, "object/key");
    }
}
