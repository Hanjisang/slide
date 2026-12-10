package com.medreport.report;

import java.nio.file.Path;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

public final class ReportModels {
    private ReportModels() {}
    public record ReportContext(String batchNo, String reportType, Iterable<Map<String, Object>> records, Map<String,Object> options) {
        public ReportContext(String batchNo,String reportType,List<Map<String,Object>> records){this(batchNo,reportType,records,Map.of());}
        public Charset charset() {
            return switch (String.valueOf(options.getOrDefault("encoding", "UTF-8"))) {
                case "UTF-8" -> StandardCharsets.UTF_8;
                case "GB18030" -> Charset.forName("GB18030");
                default -> throw new IllegalArgumentException("文件编码只支持 UTF-8 和 GB18030");
            };
        }

        public Path exportDirectory(Path root) {
            if (!Boolean.TRUE.equals(options.get("isolated"))) return root;
            if (!batchNo.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid batch number");
            return root.resolve(batchNo);
        }

        public Object document() {
            if ("RECORDS".equals(options.get("fileStructure"))) return records;
            return Map.of("batchNo", batchNo, "reportType", reportType, "records", records);
        }

        public String fileStem() {
            String stem = String.valueOf(options.getOrDefault("fileStem", batchNo));
            if (!stem.matches("[A-Za-z0-9_-]{1,180}")) throw new IllegalArgumentException("文件名不符合规范");
            return stem;
        }
    }
    public record ExportResult(Path path, String format, long size) {}
    public record ReportPackage(long batchId, Path path, String endpoint, String senderType) {}
    public enum Delivery { SUCCESS, FAILED, UNKNOWN }
    public record SendResult(boolean success, String message, Delivery delivery) {
        public SendResult(boolean success, String message) {
            this(success, message, success ? Delivery.SUCCESS : Delivery.FAILED);
        }
        public static SendResult unknown(String message) {
            return new SendResult(false, message, Delivery.UNKNOWN);
        }
    }
}
