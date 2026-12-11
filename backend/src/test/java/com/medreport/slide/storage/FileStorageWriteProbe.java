package com.medreport.slide.storage;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;

public final class FileStorageWriteProbe {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        String object = args[1];
        boolean interrupt = "interrupt".equals(args[2]);
        byte[] content = new byte[16384];
        Arrays.fill(content, (byte) 0x5a);
        var provider = new FileStorageProvider(root.toString());
        var target = new StorageTarget(1, "fixture", "FILE", null, null, null, "", "", "HOT", true);
        InputStream input = interrupt ? new InputStream() {
            private boolean first = true;

            @Override public int read(byte[] destination, int offset, int length) {
                if (first) {
                    first = false;
                    int count = Math.min(4096, length);
                    System.arraycopy(content, 0, destination, offset, count);
                    return count;
                }
                System.out.println("BLOCKED_AFTER_FIRST_CHUNK");
                System.out.flush();
                try {
                    new CountDownLatch(1).await();
                    throw new AssertionError("Unexpected release");
                } catch (InterruptedException ex) {
                    throw new IllegalStateException(ex);
                }
            }

            @Override public int read() {
                throw new UnsupportedOperationException("Expected a bulk read");
            }
        } : new ByteArrayInputStream(content);
        provider.upload(target, object, input, content.length);
        Files.writeString(root.resolve(object + ".upload-completed"), "complete");
    }
}
