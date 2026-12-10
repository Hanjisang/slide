package com.medreport.report;

import com.medreport.report.ReportModels.ExportResult;
import com.medreport.report.ReportModels.ReportContext;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Component
public class CsvReportExporter implements ReportExporter {
    private final Path reportDir;
    public CsvReportExporter(@Value("${app.report-dir}") String reportDir) { this.reportDir = Path.of(reportDir); }
    @Override public boolean supports(String format) { return "CSV".equalsIgnoreCase(format); }
    @Override public ExportResult export(ReportContext context) {
        try {
            Files.createDirectories(context.exportDirectory(reportDir)); Path path = context.exportDirectory(reportDir).resolve(context.fileStem() + ".csv");
            var records = context.records().iterator();
            var first = records.hasNext() ? records.next() : null;
            List<String> headers = first == null ? List.of("id") : new ArrayList<>(first.keySet());
            try (CSVPrinter printer = new CSVPrinter(Files.newBufferedWriter(path, context.charset(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE), CSVFormat.DEFAULT.builder().setHeader(headers.toArray(String[]::new)).get())) {
                if (first != null) printer.printRecord(headers.stream().map(first::get).toList());
                while (records.hasNext()) {
                    var record = records.next();
                    printer.printRecord(headers.stream().map(record::get).toList());
                }
            }
            return new ExportResult(path.toAbsolutePath(), "CSV", Files.size(path));
        } catch (Exception ex) { throw new IllegalStateException("CSV 导出失败", ex); }
    }
}

