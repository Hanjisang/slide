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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "200,valid,SUCCESS","201,valid,SUCCESS","202,valid,UNKNOWN","204,empty,UNKNOWN",
        "301,valid,UNKNOWN","302,valid,UNKNOWN","307,valid,UNKNOWN","308,valid,UNKNOWN",
        "400,valid,FAILED","422,valid,FAILED","500,valid,UNKNOWN","200,refused,FAILED",
        "200,wrongBatch,UNKNOWN","200,wrongLength,UNKNOWN","200,empty,UNKNOWN",
        "200,malformed,UNKNOWN","200,trailing,UNKNOWN","200,duplicate,UNKNOWN",
        "200,fraction,UNKNOWN","200,missingLength,UNKNOWN","206,valid,UNKNOWN"
    })
    void realHttpReceipt(int status,String mode,ReportModels.Delivery expected) throws Exception {
        var file=Files.writeString(directory.resolve("synthetic.csv"),"abc");
        var requests=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            try(exchange) {
                requests.incrementAndGet();
                var batch=exchange.getRequestHeaders().getFirst("X-Report-Batch");
                int length=exchange.getRequestBody().readAllBytes().length;
                String valid="{\"success\":true,\"batch\":\""+batch+"\",\"bytes\":"+length+"}";
                String body=switch(mode) {
                    case "empty" -> "";
                    case "malformed" -> "{";
                    case "trailing" -> valid+" garbage";
                    case "duplicate" -> valid.replace("{","{\"success\":false,");
                    case "refused" -> valid.replace("true","false");
                    case "wrongBatch" -> valid.replace("\"42\"","\"43\"");
                    case "wrongLength" -> valid.replace(":3}",":4}");
                    case "fraction" -> valid.replace(":3}",":3.1}");
                    case "missingLength" -> valid.replace(",\"bytes\":3","");
                    default -> valid;
                };
                if(status/100==3) exchange.getResponseHeaders().set("Location","/redirect");
                var bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status,bytes.length==0?-1:bytes.length);
                if(bytes.length>0) exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var actual=new HttpReportSender(RestClient.builder()).send(new ReportModels.ReportPackage(
                    42,file,"http://127.0.0.1:"+server.getAddress().getPort()+"/receive","HTTP"));
            System.out.printf("HTTP %d %s delivery=%s requests=%d%n",status,mode,actual.delivery(),requests.get());
            assertEquals(expected,actual.delivery());
            assertEquals(1,requests.get());
        } finally { server.stop(0); }
    }

    @Test
    void requireMatchingReceiptAndDistinguishAcceptanceFromConfirmation() throws Exception {
        var original=Files.writeString(directory.resolve("data.csv"),"abc");
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            try(exchange) {
                long size=exchange.getRequestBody().readAllBytes().length;
                var mode=exchange.getRequestURI().getPath();
                String json="""
                    {"success":true,"batch":%d,"bytes":%d}
                    """.formatted(mode.equals("/other")?2:1,mode.equals("/short")?0:size);
                byte[] bytes=json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(mode.equals("/pending")?202:200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var sender=new HttpReportSender(RestClient.builder());
            for(String mode:java.util.List.of("other","short","pending","confirmed")) {
                var result=sender.send(new ReportModels.ReportPackage(1,original,
                        "http://127.0.0.1:"+server.getAddress().getPort()+"/"+mode,"HTTP"));
                assertEquals(mode.equals("confirmed")?ReportModels.Delivery.SUCCESS:ReportModels.Delivery.UNKNOWN,result.delivery());
            }
        } finally { server.stop(0); }
    }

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
