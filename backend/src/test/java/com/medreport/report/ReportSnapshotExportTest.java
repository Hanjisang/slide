package com.medreport.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class ReportSnapshotExportTest {
    @TempDir Path root;

    @Test
    void snapshotRetainsDictionaryValueAndFilesWithSameNameRemainSeparate() throws Exception {
        var dictionary = new java.util.HashMap<>(Map.of("A", "Original"));
        var spec = new ReportSpecSnapshot(Map.of("file_format", "JSON"), List.of(Map.of(
                "dataset_code", "PATIENT", "field_code", "status", "dictionary_type", "statusMap",
                "dictionary_snapshot", dictionary)), List.of());
        String raw = spec.encode();
        dictionary.put("A", "Changed");
        var builder = new ReportPackageBuilder(null);
        var records = builder.project(List.of(Map.of("status", "A")), ReportSpecSnapshot.decode(raw).fields(), "PATIENT");
        assertEquals("Original", records.getFirst().get("status"));

        var exporter = new JsonReportExporter(new ObjectMapper(), root.toString());
        var options = Map.<String,Object>of("fileStem", "fixed", "isolated", true, "fileStructure", "RECORDS");
        var first = ReportArchive.compress(exporter.export(new ReportModels.ReportContext("A", "PATIENT", records, options)));
        var second = ReportArchive.compress(exporter.export(new ReportModels.ReportContext("B", "PATIENT", records, options)));
        assertNotEquals(first.path(), second.path());
        assertFalse(Files.exists(first.path().resolveSibling("fixed.json")));
        try (ZipFile archive = new ZipFile(first.path().toFile())) {
            try (var input = archive.getInputStream(archive.getEntry("fixed.json"))) {
                var contents = new ObjectMapper().readTree(input);
                assertTrue(contents.isArray());
                assertEquals("Original", contents.get(0).get("status").asText());
            }
        }
        ReportArchive.clean(first.path().getParent());
        assertFalse(Files.exists(first.path()));
        assertTrue(Files.exists(second.path()));
    }
}
