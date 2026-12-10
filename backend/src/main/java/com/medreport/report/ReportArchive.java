package com.medreport.report;

import com.medreport.report.ReportModels.ExportResult;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class ReportArchive {
    private ReportArchive() {}

    static ExportResult compress(ExportResult source) throws IOException {
        Path path = source.path();
        String filename = path.getFileName().toString();
        Path archive = path.resolveSibling(filename.substring(0, filename.lastIndexOf('.')) + ".zip");
        Path temporary = Files.createTempFile(path.getParent(), ".report-", ".part");
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(temporary))) {
                zip.putNextEntry(new ZipEntry(filename));
                Files.copy(path, zip);
                zip.closeEntry();
            }
            Files.move(temporary, archive, StandardCopyOption.ATOMIC_MOVE);
            Files.delete(path);
            return new ExportResult(archive, "ZIP", Files.size(archive));
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static void clean(Path directory) {
        if (!Files.isDirectory(directory)) return;
        try (var paths = Files.newDirectoryStream(directory)) {
            for (Path path : paths) Files.deleteIfExists(path);
        } catch (IOException ex) {
            LoggerFactory.getLogger(ReportArchive.class).warn("Could not clean report directory {}", directory.getFileName(), ex);
            return;
        }
        try {
            Files.deleteIfExists(directory);
        } catch (IOException ex) {
            LoggerFactory.getLogger(ReportArchive.class).warn("Could not remove report directory {}", directory.getFileName(), ex);
        }
    }
}
