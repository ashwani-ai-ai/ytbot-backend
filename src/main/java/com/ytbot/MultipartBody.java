package com.ytbot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class MultipartBody {
    public static byte[] build(String boundary, Path videoFile, String caption, String chatId) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String CRLF = "\r\n";

        writeField(out, boundary, "chat_id", chatId, CRLF);
        writeField(out, boundary, "caption", caption, CRLF);
        writeField(out, boundary, "supports_streaming", "true", CRLF);

        out.write(("--" + boundary + CRLF).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"video\"; filename=\"" + videoFile.getFileName() + "\"" + CRLF).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: application/octet-stream" + CRLF + CRLF).getBytes(StandardCharsets.UTF_8));
        out.write(Files.readAllBytes(videoFile));
        out.write(CRLF.getBytes(StandardCharsets.UTF_8));

        out.write(("--" + boundary + "--" + CRLF).getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    static void writeField(ByteArrayOutputStream out, String boundary, String name, String value, String CRLF) throws IOException {
        out.write(("--" + boundary + CRLF).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"" + CRLF + CRLF).getBytes(StandardCharsets.UTF_8));
        out.write((value + CRLF).getBytes(StandardCharsets.UTF_8));
    }
          }
