package com.medreport.report;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HttpReportSenderTest {
    @TempDir Path directory;

    @Test
    void disconnectedResponseAfterReceivingPayloadHasUnknownDelivery() throws Exception {
        Path original = Files.writeString(directory.resolve("synthetic.json"), "{\"test\":true}");
        Path received = directory.resolve("received.json");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/receive", exchange -> {
            requests.incrementAndGet();
            try (var input = exchange.getRequestBody()) {
                Files.copy(input, received);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var sender = new HttpReportSender(RestClient.builder());
            var result = sender.send(new ReportModels.ReportPackage(1, original,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/receive", "HTTP"));
            assertEquals(ReportModels.Delivery.UNKNOWN, result.delivery());
            assertEquals(1, requests.get());
            assertEquals(-1, Files.mismatch(original, received));
        } finally {
            server.stop(0);
        }
    }
}
