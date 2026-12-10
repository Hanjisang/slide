package com.medreport.report;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import com.medreport.system.AlertService;

import static com.medreport.report.ReportModels.*;

/** Chunked HTTP sender. It reads one chunk at a time and reconciles receiver status before resuming. */
@Component
public class ResumableHttpReportSender implements ReportSender {
    private final RestClient client;
    private final AlertService alerts;
    private final JdbcTemplate jdbc;
    public ResumableHttpReportSender(RestClient.Builder builder, AlertService alerts, JdbcTemplate jdbc) {
        this.client = builder.build();
        this.alerts = alerts;
        this.jdbc = jdbc;
    }
    @Override public boolean supports(String senderType){return "HTTP_RESUMABLE".equalsIgnoreCase(senderType);}
    @Override public SendResult send(ReportPackage p){
        String upload = null;
        try { Path file=p.path(); long total=Files.size(file); int chunk=8*1024*1024;
            String local = sha(file);
            upload = resumeOrInit(p, total, chunk, local);
            int n = Math.toIntExact((total + chunk - 1) / chunk);
            Map<?,?> st=client.get().uri(p.endpoint()+"/"+upload+"/status").retrieve().body(Map.class); Set<Integer> done=new HashSet<>(); Object sd=((Map<?,?>)st.get("data")).get("uploadedChunks"); if(sd instanceof List<?> l)for(Object x:l)done.add(((Number)x).intValue());
            try(RandomAccessFile in=new RandomAccessFile(file.toFile(),"r")){byte[] buf=new byte[chunk]; for(int i=0;i<n;i++){if(done.contains(i))continue;in.seek((long)i*chunk);int len=in.read(buf);byte[] payload=Arrays.copyOf(buf,len);String sha=sha(payload);client.post().uri(p.endpoint()+"/"+upload+"/chunks/"+i).contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Chunk-SHA256",sha).header("Content-Range","bytes "+((long)i*chunk)+"-"+((long)i*chunk+len-1)+"/"+total).body(new ByteArrayResource(payload)).retrieve().toBodilessEntity();}}
            Map<?,?> fin=client.post().uri(p.endpoint()+"/"+upload+"/complete").retrieve().body(Map.class);
            String remote=String.valueOf(((Map<?,?>)fin.get("data")).get("remoteSha256"));
            boolean verified = local.equalsIgnoreCase(remote);
            jdbc.update("UPDATE report_transfer_session SET status=?,last_activity_at=NOW() WHERE batch_id=? AND sender_type='HTTP_RESUMABLE' AND remote_upload_id=?",
                    verified ? "SUCCESS" : "FAILED", p.batchId(), upload);
            return verified ? new SendResult(true,"SHA-256 verified") : SendResult.unknown("接收端 SHA-256 不一致，需核对已存文件");
        }catch(Exception e){alerts.emit("REPORT_TRANSFER_FAILED","WARNING","REPORT",p.batchId(),"断点续传失败，请检查接收端状态");return upload == null ? SendResult.unknown("未确认接收端会话，须核对")
                : new SendResult(false,"已登记会话可继续断点续传");}
    }

    private String resumeOrInit(ReportPackage report, long total, int chunkSize, String hash) {
        var existing = jdbc.queryForList("""
                SELECT remote_upload_id FROM report_transfer_session
                WHERE batch_id=? AND sender_type='HTTP_RESUMABLE' AND endpoint=? AND whole_sha256=?
                ORDER BY id DESC LIMIT 1
                """, String.class, report.batchId(), report.endpoint(), hash);
        if (!existing.isEmpty()) return existing.getFirst();
        Map<?,?> init = client.post().uri(report.endpoint()+"/init").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("totalBytes",total,"chunkSize",chunkSize)).retrieve().body(Map.class);
        Map<?,?> data = (Map<?,?>) init.get("data");
        if (!(data.get("uploadId") instanceof String upload) || !upload.matches("[A-Za-z0-9_-]{1,255}")) {
            throw new IllegalStateException("invalid remote upload id");
        }
        jdbc.update("""
                INSERT INTO report_transfer_session(batch_id,sender_type,endpoint,remote_upload_id,file_path,total_bytes,chunk_size,total_chunks,whole_sha256,status,started_at,last_activity_at)
                VALUES (?,'HTTP_RESUMABLE',?,?,?,?,?,?,?,'UPLOADING',NOW(),NOW())
                """, report.batchId(),report.endpoint(),upload,report.path().toString(),total,chunkSize,
                (total + chunkSize - 1) / chunkSize,hash);
        return upload;
    }
    private String sha(byte[] b)throws Exception{return hex(MessageDigest.getInstance("SHA-256").digest(b));}
    private String sha(Path p)throws Exception{MessageDigest d=MessageDigest.getInstance("SHA-256");try(var in=Files.newInputStream(p)){byte[]b=new byte[1024*1024];for(int n;(n=in.read(b))>0;)d.update(b,0,n);}return hex(d.digest());}
    private String hex(byte[] b){StringBuilder s=new StringBuilder();for(byte x:b)s.append(String.format("%02x",x));return s.toString();}
}
