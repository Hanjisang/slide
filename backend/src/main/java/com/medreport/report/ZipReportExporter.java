package com.medreport.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medreport.report.ReportModels.ExportResult;
import com.medreport.report.ReportModels.ReportContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Component
public class ZipReportExporter implements ReportExporter {
    private final ObjectMapper mapper;
    private final Path reportDir;
    public ZipReportExporter(ObjectMapper mapper, @Value("${app.report-dir}") String reportDir) { this.mapper = mapper; this.reportDir = Path.of(reportDir); }
    @Override public boolean supports(String format) { return "ZIP".equalsIgnoreCase(format); }
    @Override public boolean supports(String format,String reportType){return supports(format)&&!"PATHOLOGY_PACKAGE".equalsIgnoreCase(reportType);}
    @Override public ExportResult export(ReportContext context) {
        try {
            Files.createDirectories(context.exportDirectory(reportDir)); Path path = context.exportDirectory(reportDir).resolve(context.fileStem() + ".zip");
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE))) {
                zip.putNextEntry(new ZipEntry(context.fileStem() + ".json"));
                var writer = new java.io.OutputStreamWriter(zip, context.charset());
                try (var json = mapper.createGenerator(writer)) {
                    json.disable(com.fasterxml.jackson.core.JsonGenerator.Feature.AUTO_CLOSE_TARGET);
                    mapper.writeValue(json, context.document());
                }
                writer.flush();
                zip.closeEntry();
            }
            return new ExportResult(path.toAbsolutePath(), "ZIP", Files.size(path));
        } catch (Exception ex) { throw new IllegalStateException("ZIP 导出失败", ex); }
    }
}
