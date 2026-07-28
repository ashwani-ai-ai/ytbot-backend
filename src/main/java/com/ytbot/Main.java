package com.ytbot;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;

public class Main {

    static final String BOT_TOKEN = require("BOT_TOKEN");
    static final String CHANNEL_ID = System.getenv().getOrDefault("CHANNEL_ID", "-1004457160092");
    static final String API_SECRET = System.getenv().getOrDefault("API_SECRET", "");
    static final String TELEGRAM_API = "https://api.telegram.org/bot" + BOT_TOKEN;
    static final long MAX_FILESIZE_BYTES = 50L * 1024 * 1024;

    static final HttpClient client = HttpClient.newHttpClient();

    static String require(String key) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) throw new RuntimeException("Missing required env var: " + key);
        return v;
    }

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/extract", new ExtractHandler());
        server.createContext("/", new HealthHandler());
        server.setExecutor(null);
        server.start();
        System.out.println("Server started on port " + port);
    }

    static class HealthHandler implements HttpHandler {
        public void handle(HttpExchange exchange) throws IOException {
            byte[] resp = "{\"status\":\"running\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(resp); }
        }
    }

    static class ExtractHandler implements HttpHandler {
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, 405, new JSONObject().put("ok", false).put("error", "method not allowed"));
                return;
            }

            String secretHeader = exchange.getRequestHeaders().getFirst("X-API-Secret");
            if (!API_SECRET.isBlank() && !API_SECRET.equals(secretHeader)) {
                respond(exchange, 401, new JSONObject().put("ok", false).put("error", "unauthorized"));
                return;
            }

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JSONObject json;
            try {
                json = new JSONObject(body);
            } catch (Exception e) {
                respond(exchange, 400, new JSONObject().put("ok", false).put("error", "invalid json"));
                return;
            }

            String url = json.optString("url", null);
            String replyChatId = json.has("chat_id") ? String.valueOf(json.get("chat_id")) : null;

            if (url == null || url.isBlank()) {
                respond(exchange, 400, new JSONObject().put("ok", false).put("error", "missing url"));
                return;
            }

            if (replyChatId != null) sendTelegramMessage(replyChatId, "Downloading… this may take a moment.");

            Path tmpDir = Files.createTempDirectory("ytdl-" + UUID.randomUUID());
            try {
                Path result = runYtDlp(url, tmpDir);
                if (result == null) {
                    String msg = "Download failed.";
                    if (replyChatId != null) sendTelegramMessage(replyChatId, msg);
                    respond(exchange, 500, new JSONObject().put("ok", false).put("error", msg));
                    return;
                }

                long size = Files.size(result);
                if (size > MAX_FILESIZE_BYTES) {
                    String msg = "Video too large for a standard bot upload (50MB limit).";
                    if (replyChatId != null) sendTelegramMessage(replyChatId, msg);
                    respond(exchange, 413, new JSONObject().put("ok", false).put("error", msg));
                    return;
                }

                String caption = result.getFileName().toString();
                JSONObject uploadResult;
                try {
                    uploadResult = sendVideoToChannel(result, caption);
                } catch (Exception e) {
                    String msg = "Upload to channel failed: " + e.getMessage();
                    if (replyChatId != null) sendTelegramMessage(replyChatId, msg);
                    respond(exchange, 500, new JSONObject().put("ok", false).put("error", msg));
                    return;
                }

                if (replyChatId != null) sendTelegramMessage(replyChatId, "Done — posted to the channel.");
                respond(exchange, 200, new JSONObject().put("ok", true).put("telegram_result", uploadResult));

            } catch (Exception e) {
                respond(exchange, 500, new JSONObject().put("ok", false).put("error", e.getMessage()));
            } finally {
                deleteRecursively(tmpDir);
            }
        }
    }

    static Path runYtDlp(String url, Path tmpDir) throws IOException, InterruptedException {
        String outputTemplate = tmpDir.resolve("%(id)s.%(ext)s").toString();

        ProcessBuilder pb = new ProcessBuilder(
                "yt-dlp",
                "-f", "best[filesize<" + MAX_FILESIZE_BYTES + "]/best",
                "--merge-output-format", "mp4",
                "--no-playlist",
                "-o", outputTemplate,
                url
        );
        pb.redirectErrorStream(true);
        Process process = pb.start();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                System.out.println("[yt-dlp] " + line);
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) return null;

        try (Stream<Path> files = Files.list(tmpDir)) {
            return files.filter(Files::isRegularFile).findFirst().orElse(null);
        }
    }

    static void sendTelegramMessage(String chatId, String text) {
        try {
            String form = "chat_id=" + urlEncode(chatId) + "&text=" + urlEncode(text);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(TELEGRAM_API + "/sendMessage"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .timeout(java.time.Duration.ofSeconds(15))
                    .build();
            client.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            System.out.println("Failed to send status message: " + e.getMessage());
        }
    }

    static JSONObject sendVideoToChannel(Path videoFile, String caption) throws Exception {
        String boundary = "----YtBotBoundary" + UUID.randomUUID();
        byte[] body = MultipartBody.build(boundary, videoFile, caption, CHANNEL_ID);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(TELEGRAM_API + "/sendVideo"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .timeout(java.time.Duration.ofSeconds(300))
                .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        return new JSONObject(resp.body());
    }

    static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static void respond(HttpExchange exchange, int status, JSONObject json) throws IOException {
        byte[] resp = json.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, resp.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(resp); }
    }

    static void deleteRecursively(Path path) {
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {}
    }
}
