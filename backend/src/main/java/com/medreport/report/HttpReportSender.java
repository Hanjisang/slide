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
            String response = client.post().uri(reportPackage.endpoint()).contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header("X-Report-Batch", String.valueOf(reportPackage.batchId()))
                    .body(new FileSystemResource(reportPackage.path())).retrieve().body(String.class);
            return new SendResult(true, response == null ? "success" : response);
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

