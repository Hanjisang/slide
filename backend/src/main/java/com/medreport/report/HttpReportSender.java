package com.medreport.report;

import com.medreport.report.ReportModels.ReportPackage;
import com.medreport.report.ReportModels.SendResult;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpReportSender implements ReportSender {
    private final RestClient client;
    public HttpReportSender(RestClient.Builder builder) {
        var requestFactory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(java.time.Duration.ofSeconds(10));
        requestFactory.setReadTimeout(java.time.Duration.ofMinutes(2));
        this.client = builder.clone().requestFactory(requestFactory).build();
    }
    @Override public boolean supports(String senderType) { return "HTTP".equalsIgnoreCase(senderType); }
    @Override public SendResult send(ReportPackage reportPackage) {
        try {
            var response = client.post().uri(reportPackage.endpoint()).contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header("X-Report-Batch", String.valueOf(reportPackage.batchId()))
                    .body(new FileSystemResource(reportPackage.path())).retrieve().toEntity(String.class);
            if(response.getStatusCode().value()==202 || response.getBody()==null)
                return SendResult.unknown("已发送，等待接收确认");
            try {
                var ack=new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getBody());
                if(ack!=null && ack.path("success").isBoolean() &&
                        String.valueOf(reportPackage.batchId()).equals(ack.path("batch").asText())) {
                    if(!ack.path("success").booleanValue()) return new SendResult(false,"接收端明确拒绝批次");
                    if(!ack.has("bytes") || ack.path("bytes").asLong(-1)==java.nio.file.Files.size(reportPackage.path()))
                        return new SendResult(true,"接收方确认批次 "+reportPackage.batchId());
                }
            } catch(com.fasterxml.jackson.core.JsonProcessingException ignored) { /* No verifiable receipt. */ }
            return SendResult.unknown("已发送，响应缺少可核对的批次确认");
        } catch (org.springframework.web.client.RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (java.util.Set.of(400, 401, 403, 404, 405, 413, 415, 422).contains(status)) {
                return new SendResult(false, "接收端明确拒绝请求，HTTP " + status);
            }
            return SendResult.unknown("接收端响应不能证明送达状态，HTTP " + status);
        } catch (Exception ex) {
            return SendResult.unknown("HTTP 通信中断，需核对接收结果");
        }
    }
}

