package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneUnavailableException;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

@Component
public class RestControlPlaneClient implements ControlPlaneClientPort, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RestControlPlaneClient.class);
    private static final String DEFAULT_TARGETS_API_PATH = "/internal/v1/targets/";
    private static final String DEFAULT_STRATEGIES_API_PATH = "/internal/v1/strategies/";
    private static final Pattern VALID_TARGET_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final String baseUrl;
    private final URI baseUri;
    private final String targetsApiPath;
    private final String strategiesApiPath;
    private final ObjectMapper objectMapper;
    private final ExecutorService executor;
    private final HttpClient httpClient;

    public RestControlPlaneClient(String baseUrl, ObjectMapper objectMapper) {
        this(baseUrl, DEFAULT_TARGETS_API_PATH, DEFAULT_STRATEGIES_API_PATH, objectMapper);
    }

    public RestControlPlaneClient(String baseUrl, String targetsApiPath, ObjectMapper objectMapper) {
        this(baseUrl, targetsApiPath, DEFAULT_STRATEGIES_API_PATH, objectMapper);
    }

    @Autowired
    public RestControlPlaneClient(
            @Value("${control-plane.base-url:http://localhost:8081}") String baseUrl,
            @Value("${control-plane.targets-path:/internal/v1/targets/}") String targetsApiPath,
            @Value("${control-plane.strategies-path:/internal/v1/strategies/}") String strategiesApiPath,
            ObjectMapper objectMapper
    ) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("control-plane.base-url must not be blank");
        }
        this.targetsApiPath = normalizeApiPath(targetsApiPath, "control-plane.targets-path");
        this.strategiesApiPath = normalizeApiPath(strategiesApiPath, "control-plane.strategies-path");
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.baseUri = URI.create(this.baseUrl);
        if (this.baseUri.getScheme() == null || this.baseUri.getHost() == null) {
            throw new IllegalArgumentException("control-plane.base-url must be an absolute HTTP URI: " + baseUrl);
        }
        this.objectMapper = objectMapper;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.httpClient = HttpClient.newBuilder()
                .executor(this.executor)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public Optional<String> fetchScriptBody(String scriptUri) {
        if (scriptUri == null || scriptUri.isBlank()) {
            throw new IllegalArgumentException("script_uri must not be null or blank");
        }
        URI targetUri = resolveAndValidateScriptUri(scriptUri);
        return getJson(targetUri).flatMap(root -> {
            JsonNode scriptNode = root.get("script_body");
            return scriptNode != null && scriptNode.isString()
                    ? Optional.of(scriptNode.asString())
                    : Optional.empty();
        });
    }

    @Override
    public Optional<TargetPolicyConfig> fetchTargetConfig(String targetId) {
        if (targetId == null || !VALID_TARGET_ID.matcher(targetId).matches()) {
            throw new IllegalArgumentException("Invalid targetId: " + targetId);
        }
        String encodedId = URLEncoder.encode(targetId, StandardCharsets.UTF_8).replace("+", "%20");
        URI targetUri = URI.create(baseUrl + targetsApiPath + encodedId);
        return getJson(targetUri).map(root -> parseTargetConfig(targetId, root));
    }

    private URI resolveAndValidateScriptUri(String scriptUri) {
        String lower = scriptUri.toLowerCase(Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c")) {
            throw new IllegalArgumentException("script_uri must not contain encoded path traversal sequences: " + scriptUri);
        }
        URI parsed;
        try {
            parsed = URI.create(scriptUri);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid script_uri: " + scriptUri, ex);
        }
        if (parsed.getRawUserInfo() != null || parsed.getUserInfo() != null) {
            throw new IllegalArgumentException("script_uri must not contain userinfo: " + scriptUri);
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("script_uri must not contain query or fragment: " + scriptUri);
        }
        URI resolved;
        if (scriptUri.startsWith("http://") || scriptUri.startsWith("https://")) {
            resolved = parsed;
        } else if (scriptUri.startsWith("/") && !scriptUri.startsWith("//")) {
            resolved = baseUri.resolve(parsed);
        } else {
            throw new IllegalArgumentException(
                    "script_uri must be an absolute http(s) URI or root-relative path starting with '/': " + scriptUri
            );
        }
        URI normalized = resolved.normalize();
        if (normalized.getRawUserInfo() != null || normalized.getUserInfo() != null
                || normalized.getRawQuery() != null || normalized.getRawFragment() != null) {
            throw new IllegalArgumentException("script_uri must not contain userinfo, query, or fragment: " + scriptUri);
        }
        if (!isSameOrigin(baseUri, normalized)) {
            throw new IllegalArgumentException("Refusing cross-origin script_uri outside control-plane: " + scriptUri);
        }
        String path = normalized.getPath();
        if (path == null || !path.startsWith(strategiesApiPath)) {
            throw new IllegalArgumentException(
                    "Refusing script_uri outside strategies path '" + strategiesApiPath + "': " + scriptUri
            );
        }
        return normalized;
    }

    private static String normalizeApiPath(String path, String propertyName) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException(propertyName + " must not be null or blank");
        }
        String withLeading = path.startsWith("/") ? path : "/" + path;
        return withLeading.endsWith("/") ? withLeading : withLeading + "/";
    }

    private static boolean isSameOrigin(URI expected, URI actual) {
        if (actual.getScheme() == null || actual.getHost() == null) {
            return false;
        }
        String expectedScheme = expected.getScheme().toLowerCase(Locale.ROOT);
        String actualScheme = actual.getScheme().toLowerCase(Locale.ROOT);
        int expectedPort = expected.getPort() > 0 ? expected.getPort() : ("https".equals(expectedScheme) ? 443 : 80);
        int actualPort = actual.getPort() > 0 ? actual.getPort() : ("https".equals(actualScheme) ? 443 : 80);
        return expectedScheme.equals(actualScheme)
                && expected.getHost().equalsIgnoreCase(actual.getHost())
                && expectedPort == actualPort;
    }

    private Optional<JsonNode> getJson(URI uri) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                String body = response.body();
                if (body == null || body.isBlank()) {
                    throw new ControlPlaneUnavailableException(
                            "Control plane GET " + uri + " returned empty HTTP " + status + " body"
                    );
                }
                JsonNode root = objectMapper.readTree(body);
                if (root == null || !root.isObject()) {
                    throw new ControlPlaneUnavailableException(
                            "Control plane GET " + uri + " returned non-object JSON payload"
                    );
                }
                return Optional.of(root);
            }
            if (status == 404) {
                log.warn("Control plane GET {} returned HTTP 404", uri);
                return Optional.empty();
            }
            throw new ControlPlaneUnavailableException(
                    "Control plane GET " + uri + " returned unexpected HTTP " + status
            );
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ControlPlaneUnavailableException("Interrupted while calling control plane " + uri, ex);
        } catch (IOException ex) {
            throw new ControlPlaneUnavailableException("Control plane GET " + uri + " failed: " + ex.getMessage(), ex);
        } catch (JacksonException ex) {
            throw new ControlPlaneUnavailableException("Control plane GET " + uri + " returned invalid JSON: " + ex.getMessage(), ex);
        }
    }

    private TargetPolicyConfig parseTargetConfig(String targetId, JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new ControlPlaneUnavailableException("Malformed target config for " + targetId + ": root must be a JSON object");
        }
        JsonNode policyNode = root.get("policy");
        String policyId = "default";
        ValidationMode validationMode = ValidationMode.ASYNC;
        EmitMode emitMode = EmitMode.SINGLE;

        if (policyNode != null && !policyNode.isNull()) {
            if (!policyNode.isObject()) {
                throw new ControlPlaneUnavailableException(
                        "Malformed target config for " + targetId + ": 'policy' must be a JSON object"
                );
            }
            JsonNode policyIdNode = policyNode.get("policy_id");
            if (policyIdNode != null && !policyIdNode.isNull()) {
                if (!policyIdNode.isString() || policyIdNode.asString().isBlank()) {
                    throw new IllegalArgumentException("Invalid policy_id in target config for " + targetId);
                }
                policyId = policyIdNode.asString();
            }
            JsonNode validationNode = policyNode.get("validation_mode");
            if (validationNode != null && !validationNode.isNull()) {
                if (!validationNode.isString()) {
                    throw new IllegalArgumentException("Invalid non-string validation_mode for target " + targetId);
                }
                validationMode = switch (validationNode.asString()) {
                    case "sync" -> ValidationMode.SYNC;
                    case "async" -> ValidationMode.ASYNC;
                    default -> throw new IllegalArgumentException(
                            "Unsupported validation_mode '" + validationNode.asString() + "' for target " + targetId
                    );
                };
            }
            JsonNode emitNode = policyNode.get("emit_mode");
            if (emitNode != null && !emitNode.isNull()) {
                if (!emitNode.isString()) {
                    throw new IllegalArgumentException("Invalid non-string emit_mode for target " + targetId);
                }
                emitMode = switch (emitNode.asString()) {
                    case "single" -> EmitMode.SINGLE;
                    case "split_array" -> EmitMode.SPLIT_ARRAY;
                    default -> throw new IllegalArgumentException(
                            "Unsupported emit_mode '" + emitNode.asString() + "' for target " + targetId
                    );
                };
            }
        }

        Map<String, Object> outputSchema = Map.of();
        JsonNode schemaNode = root.get("output_schema");
        if (schemaNode != null && !schemaNode.isNull()) {
            if (!schemaNode.isObject()) {
                throw new ControlPlaneUnavailableException(
                        "Malformed target config for " + targetId + ": 'output_schema' must be a JSON object"
                );
            }
            outputSchema = objectMapper.convertValue(schemaNode, MAP_TYPE);
        }
        return new TargetPolicyConfig(targetId, policyId, validationMode, emitMode, outputSchema);
    }

    @PreDestroy
    @Override
    public void close() {
        httpClient.close();
        executor.close();
    }
}
