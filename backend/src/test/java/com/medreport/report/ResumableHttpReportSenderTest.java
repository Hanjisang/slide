package com.medreport.report;

import com.medreport.system.AlertService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class ResumableHttpReportSenderTest {
    @TempDir Path root;

    @Test
    void retriesExistingSessionUsingPostAndSkipsReceivedChunk() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), eq(String.class), eq(1L), anyString(), anyString()))
                .thenReturn(List.of(), List.of("session1"));
        var sender = new ResumableHttpReportSender(builder, mock(AlertService.class), jdbc);
        byte[] file = new byte[8 * 1024 * 1024 + 1];
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file));
        Path path = Files.write(root.resolve("payload.bin"), file);
        String endpoint = "http://localhost/resumable";
        String upload = endpoint + "/session1";
        server.expect(requestTo(endpoint + "/init")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"data\":{\"uploadId\":\"session1\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(upload + "/status")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":{\"uploadedChunks\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(upload + "/chunks/0")).andExpect(method(HttpMethod.POST)).andRespond(withSuccess());
        server.expect(requestTo(upload + "/chunks/1")).andExpect(method(HttpMethod.POST)).andRespond(withServerError());
        server.expect(requestTo(upload + "/status")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":{\"uploadedChunks\":[0]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(upload + "/chunks/1")).andExpect(method(HttpMethod.POST)).andRespond(withSuccess());
        server.expect(requestTo(upload + "/complete")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"data\":{\"remoteSha256\":\"" + hash + "\"}}", MediaType.APPLICATION_JSON));
        var report = new ReportModels.ReportPackage(1, path, endpoint, "HTTP_RESUMABLE");
        assertFalse(sender.send(report).success());
        assertTrue(sender.send(report).success());
        server.verify();
    }
}
