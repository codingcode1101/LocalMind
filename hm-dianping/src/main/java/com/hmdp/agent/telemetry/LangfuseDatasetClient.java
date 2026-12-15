package com.hmdp.agent.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

public final class LangfuseDatasetClient {
    private final String baseUrl;
    private final String authHeader;
    private final HttpClient http;
    private final ObjectMapper json;

    public LangfuseDatasetClient(String baseUrl, String publicKey, String secretKey, ObjectMapper json) {
        String normalized = (baseUrl == null || baseUrl.isBlank()) ? "https://cloud.langfuse.com" : baseUrl.strip();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        this.baseUrl = normalized;
        this.authHeader = AgentTelemetry.basicAuthHeader(publicKey.strip(), secretKey.strip());
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.json = json;
    }

    public JsonNode ensureDataset(String name, String description) throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("description", description);
        return post("/api/public/v2/datasets", body);
    }

    public JsonNode upsertDatasetItem(String datasetName, String itemId, Object input,
                                      Object expectedOutput, Map<String, Object> metadata)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("datasetName", datasetName);
        body.put("id", itemId);
        body.put("input", input);
        body.put("expectedOutput", expectedOutput);
        if (metadata != null && !metadata.isEmpty()) {
            body.put("metadata", metadata);
        }
        return post("/api/public/dataset-items", body);
    }

    public JsonNode createDatasetRunItem(String runName, String runDescription, String datasetItemId,
                                         String traceId, Map<String, Object> metadata)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runName", runName);
        body.put("runDescription", runDescription);
        body.put("datasetItemId", datasetItemId);
        body.put("traceId", traceId);
        if (metadata != null && !metadata.isEmpty()) {
            body.put("metadata", metadata);
        }
        return post("/api/public/dataset-run-items", body);
    }

    public JsonNode submitScore(String traceId, String observationId, String name, double value, String comment)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", traceId);
        if (observationId != null && !observationId.isBlank()) {
            body.put("observationId", observationId);
        }
        body.put("name", name);
        body.put("value", value);
        body.put("dataType", "NUMERIC");
        if (comment != null && !comment.isBlank()) {
            body.put("comment", comment);
        }
        return post("/api/public/scores", body);
    }

    private JsonNode post(String path, Map<String, Object> payload) throws IOException, InterruptedException {
        String serialized = json.writeValueAsString(payload);
        IOException lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", authHeader)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(serialized))
                    .build();
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IOException("Langfuse API " + path + " failed: HTTP " + response.statusCode() + " - " + response.body());
                }
                return response.body() == null || response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
            } catch (IOException e) {
                lastError = e;
                if (attempt == 3) {
                    throw e;
                }
                Thread.sleep(300L * attempt);
            }
        }
        throw lastError;
    }
}
