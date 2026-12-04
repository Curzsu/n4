package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class OpenAiClient {
    record Answer(String text, Integer tokens) { }

    static final class HttpFailure extends IOException {
        private final int status;
        private final long retryDelaySeconds;

        private HttpFailure(String path, HttpResponse<?> response) {
            super(path + " returned HTTP " + response.statusCode());
            status = response.statusCode();
            retryDelaySeconds = response.headers().firstValue("Retry-After")
                    .filter(value -> value.matches("\\d{1,9}")).map(Long::parseLong)
                    .orElse(status == 429 ? 15L : 3L);
        }
    }

    private record Endpoint(String baseUrl, String key, String model) {
        private Endpoint {
            baseUrl = baseUrl.replaceAll("/+$", "");
        }

        void requireModel(String setting) {
            if (baseUrl.isBlank() || model.isBlank()) {
                throw new IllegalArgumentException("Missing BASE_URL or " + setting + " in .env");
            }
        }
    }

    private final ObjectMapper json;
    private final Endpoint chat;
    private final Endpoint embedding;
    private final long chatIntervalNanos;
    private long nextChatStart = System.nanoTime();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    OpenAiClient(Environment environment, ObjectMapper json) {
        this.json = json;
        long intervalMs = environment.getProperty("NL2SQL_CHAT_MIN_INTERVAL_MS", Long.class, 0L);
        if (intervalMs < 0 || intervalMs > 60_000) {
            throw new IllegalArgumentException("NL2SQL_CHAT_MIN_INTERVAL_MS must be between 0 and 60000");
        }
        chatIntervalNanos = TimeUnit.MILLISECONDS.toNanos(intervalMs);
        String base = environment.getProperty("BASE_URL", "");
        String key = environment.getProperty("API_KEY", "");
        String embeddingBase = environment.getProperty("EMBEDDING_BASE_URL", "");
        String embeddingKey = environment.getProperty("EMBEDDING_API_KEY", "");
        chat = new Endpoint(base, key, environment.getProperty("MODEL", ""));
        embedding = new Endpoint(embeddingBase.isBlank() ? base : embeddingBase,
                embeddingKey.isBlank() && embeddingBase.isBlank() ? key : embeddingKey,
                environment.getProperty("EMBEDDING_MODEL", ""));
        chat.requireModel("MODEL");
        embedding.requireModel("EMBEDDING_MODEL");
    }

    String embeddingIdentity() {
        return embedding.baseUrl() + "\n" + embedding.model();
    }

    void awaitChatSlot() throws InterruptedException {
        long remaining = nextChatStart - System.nanoTime();
        if (remaining > 0) {
            Thread.sleep(Duration.ofNanos(remaining));
        }
        nextChatStart = System.nanoTime() + chatIntervalNanos;
    }

    boolean scheduleRetry(HttpFailure failure, int retries) {
        if (chatIntervalNanos == 0 || retries >= 2 || failure.retryDelaySeconds > 60
                || failure.status != 429 && failure.status != 503) {
            return false;
        }
        nextChatStart = Math.max(nextChatStart, System.nanoTime() + TimeUnit.SECONDS.toNanos(failure.retryDelaySeconds));
        System.err.printf("Chat request returned HTTP %d; scheduling retry %d of 2.%n", failure.status, retries + 1);
        return true;
    }

    List<double[]> embeddings(List<String> input) throws IOException, InterruptedException {
        JsonNode response = post(embedding, "/embeddings", Map.of(
                "model", embedding.model(), "input", input, "encoding_format", "float"));
        JsonNode data = response.path("data");
        if (!data.isArray() || data.size() != input.size()) {
            throw new IOException("Unexpected embedding count");
        }
        double[][] vectors = new double[input.size()][];
        for (JsonNode item : data) {
            int index = item.path("index").asInt(-1);
            if (index < 0 || index >= input.size() || vectors[index] != null) {
                throw new IOException("Invalid embedding index");
            }
            vectors[index] = json.treeToValue(item.path("embedding"), double[].class);
        }
        return Arrays.asList(vectors);
    }

    Answer generate(String system, String user) throws IOException, InterruptedException {
        JsonNode response = post(chat, "/chat/completions", Map.of("model", chat.model(), "temperature", 0,
                "messages", List.of(Map.of("role", "system", "content", system),
                        Map.of("role", "user", "content", user))));
        String text = response.path("choices").path(0).path("message").path("content").asText("");
        if (text.isBlank()) {
            throw new IOException("Chat completion returned no SQL");
        }
        JsonNode total = response.path("usage").path("total_tokens");
        return new Answer(text, total.isIntegralNumber() ? total.intValue() : null);
    }

    private JsonNode post(Endpoint endpoint, String path, Object body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(endpoint.baseUrl() + path))
                .timeout(Duration.ofSeconds(60)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        if (!endpoint.key().isBlank()) {
            request.header("Authorization", "Bearer " + endpoint.key());
        }
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new HttpFailure(path, response);
        }
        return json.readTree(response.body());
    }
}
