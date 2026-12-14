package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;

@Component
public class RestControlPlaneClient implements ControlPlaneClientPort {

    private static final Logger log = LoggerFactory.getLogger(RestControlPlaneClient.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public RestControlPlaneClient(
            @Value("${control-plane.base-url:http://localhost:8081}") String baseUrl,
            ObjectMapper objectMapper
    ) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public Optional<String> fetchScriptBody(String scriptUri) {
        if (scriptUri == null || scriptUri.isBlank()) {
            return Optional.empty();
        }
        String url = scriptUri.startsWith("http") ? scriptUri : baseUrl + scriptUri;
        return getJson(url).flatMap(root -> {
            JsonNode scriptNode = root.get("script_body");
            return scriptNode != null && scriptNode.isString()
                    ? Optional.of(scriptNode.asString())
                    : Optional.empty();
        });
    }

    @Override
    public Optional<TargetPolicyConfig> fetchTargetConfig(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            return Optional.empty();
        }
        String url = baseUrl + "/internal/v1/targets/" + targetId;
        return getJson(url).map(root -> parseTargetConfig(targetId, root));
    }

    private Optional<JsonNode> getJson(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300 && response.body() != null) {
                return Optional.of(objectMapper.readTree(response.body()));
            }
            log.warn("Control plane GET {} returned HTTP {}", url, response.statusCode());
            return Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | RuntimeException ex) {
            log.warn("Control plane GET {} failed: {}", url, ex.getMessage());
            return Optional.empty();
        }
    }

    private TargetPolicyConfig parseTargetConfig(String targetId, JsonNode root) {
        JsonNode policyNode = root.get("policy");
        String policyId = "default";
        ValidationMode validationMode = ValidationMode.ASYNC;
        EmitMode emitMode = EmitMode.SINGLE;

        if (policyNode != null && policyNode.isObject()) {
            if (policyNode.has("policy_id") && policyNode.get("policy_id").isString()) {
                policyId = policyNode.get("policy_id").asString();
            }
            if (policyNode.has("validation_mode") && "sync".equals(policyNode.get("validation_mode").asString())) {
                validationMode = ValidationMode.SYNC;
            }
            if (policyNode.has("emit_mode") && "split_array".equals(policyNode.get("emit_mode").asString())) {
                emitMode = EmitMode.SPLIT_ARRAY;
            }
        }

        Map<String, Object> outputSchema = Map.of();
        JsonNode schemaNode = root.get("output_schema");
        if (schemaNode != null && schemaNode.isObject()) {
            outputSchema = objectMapper.convertValue(schemaNode, MAP_TYPE);
        }
        return new TargetPolicyConfig(targetId, policyId, validationMode, emitMode, outputSchema);
    }

    @PreDestroy
    public void shutdown() {
        httpClient.close();
    }
}
