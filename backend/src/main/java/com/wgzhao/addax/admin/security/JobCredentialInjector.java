package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.audit.AuditSanitizer;
import com.wgzhao.addax.admin.exception.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Handles late JSON-AST credential injection, deterministic cache template validation, recursive
 * snapshot redaction, and canonical SHA-256 digest computation for Addax job JSONs.
 *
 * <p>Credentials are always injected via Jackson AST node assignment (never string substitution),
 * so passwords containing {@code ${...}}, quotes, backslashes, or newlines remain valid JSON and
 * never trigger secondary placeholder expansion.</p>
 */
@Component
@RequiredArgsConstructor
public class JobCredentialInjector
{
    public static final String SOURCE_PASSWORD_PLACEHOLDER = "${__ADDAX_SOURCE_PASSWORD__}";
    public static final String TARGET_PASSWORD_PLACEHOLDER = "${__ADDAX_TARGET_PASSWORD__}";
    public static final String REDACTED = "[REDACTED]";

    private final ObjectMapper objectMapper;

    public record CacheValidationResult(boolean valid, String reason)
    {
        public static CacheValidationResult ok()
        {
            return new CacheValidationResult(true, null);
        }

        public static CacheValidationResult invalid(String reason)
        {
            return new CacheValidationResult(false, reason);
        }
    }

    /**
     * Deterministically checks whether a cached {@code etl_job.job} template is safe to reuse:
     * non-empty valid JSON, every managed credential slot holds its expected placeholder, and no
     * unexpected sensitive keys appear anywhere in the tree.
     */
    public CacheValidationResult validateCachedTemplate(String jobJson)
    {
        if (jobJson == null || jobJson.isBlank()) {
            return CacheValidationResult.invalid("缓存任务模板为空");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(jobJson);
        }
        catch (Exception ex) {
            return CacheValidationResult.invalid("缓存任务模板不是合法 JSON");
        }
        if (!(root instanceof ObjectNode)) {
            return CacheValidationResult.invalid("缓存任务模板根节点不是 JSON 对象");
        }
        JsonNode content = root.path("job").path("content");
        if (!content.isObject()) {
            return CacheValidationResult.invalid("缓存任务模板缺少 job.content 对象");
        }
        JsonNode readerParam = content.path("reader").path("parameter");
        JsonNode writerParam = content.path("writer").path("parameter");
        if (!readerParam.isObject() || !writerParam.isObject()) {
            return CacheValidationResult.invalid("缓存任务模板缺少 reader/writer parameter 对象");
        }

        List<String> violations = new ArrayList<>();
        validateTree(root, "", violations);
        if (!violations.isEmpty()) {
            return CacheValidationResult.invalid("缓存任务模板包含非占位符凭据或违规敏感键: "
                + String.join(", ", violations));
        }
        return CacheValidationResult.ok();
    }

    /**
     * Injects plaintext source/target passwords directly into JSON AST nodes right before writing
     * the ephemeral execution file. Never uses string replacement.
     */
    public String injectCredentials(String templateJobJson, String sourcePlainPassword, String targetPlainPassword)
    {
        if (templateJobJson == null || templateJobJson.isBlank()) {
            throw new ApiException(400, "采集任务模板为空，无法注入凭据");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(templateJobJson);
        }
        catch (Exception ex) {
            throw new ApiException(500, "采集任务模板不是合法 JSON，无法注入凭据: " + ex.getMessage());
        }
        if (!(root instanceof ObjectNode)) {
            throw new ApiException(500, "采集任务模板根节点不是 JSON 对象");
        }

        String safeSource = sourcePlainPassword == null ? "" : sourcePlainPassword;
        String safeTarget = targetPlainPassword == null ? "" : targetPlainPassword;

        JsonNode content = root.path("job").path("content");
        if (content.path("reader").path("parameter") instanceof ObjectNode readerParam) {
            replaceSlotIfPlaceholder(readerParam, "password", SOURCE_PASSWORD_PLACEHOLDER, safeSource);
            replaceSlotIfPlaceholder(readerParam, "accessKey", SOURCE_PASSWORD_PLACEHOLDER, safeSource);
        }
        if (content.path("writer").path("parameter") instanceof ObjectNode writerParam) {
            replaceSlotIfPlaceholder(writerParam, "password", TARGET_PASSWORD_PLACEHOLDER, safeTarget);
        }

        try {
            return objectMapper.writeValueAsString(root);
        }
        catch (Exception ex) {
            throw new ApiException(500, "序列化执行任务 JSON 失败: " + ex.getMessage());
        }
    }

    /**
     * Recursively redacts every sensitive key (matching {@link AuditSanitizer#isSensitiveKey}) to
     * {@code "[REDACTED]"} across all objects and arrays in a job JSON.
     */
    public String redactJobJson(String jobJson)
    {
        if (jobJson == null || jobJson.isBlank()) {
            return jobJson;
        }
        try {
            JsonNode root = objectMapper.readTree(jobJson);
            redactNode(root);
            return objectMapper.writeValueAsString(root);
        }
        catch (Exception ex) {
            throw new ApiException(500, "脱敏任务快照 JSON 失败: " + ex.getMessage());
        }
    }

    /**
     * Checks whether a stored job snapshot contains any sensitive key whose value is not yet
     * {@code "[REDACTED]"}.
     */
    public boolean hasUnredactedSensitiveValues(String jobJson)
    {
        if (jobJson == null || jobJson.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(jobJson);
            return containsUnredacted(root);
        }
        catch (Exception ex) {
            return false;
        }
    }

    public static String sha256(String value)
    {
        if (value == null) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        }
        catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static void replaceSlotIfPlaceholder(
        ObjectNode parameter, String key, String expectedPlaceholder, String plainValue)
    {
        JsonNode existing = parameter.get(key);
        if (existing != null && existing.isTextual() && expectedPlaceholder.equals(existing.asText())) {
            parameter.put(key, plainValue);
        }
    }

    private static void validateTree(JsonNode node, String path, List<String> violations)
    {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                String currentPath = path.isEmpty() ? key : path + "." + key;
                if (AuditSanitizer.isSensitiveKey(key)) {
                    if (isAllowedReaderSlot(currentPath)) {
                        if (!val.isTextual() || !SOURCE_PASSWORD_PLACEHOLDER.equals(val.asText())) {
                            violations.add(currentPath);
                        }
                    }
                    else if (isAllowedWriterSlot(currentPath)) {
                        if (!val.isTextual() || !TARGET_PASSWORD_PLACEHOLDER.equals(val.asText())) {
                            violations.add(currentPath);
                        }
                    }
                    else {
                        violations.add(currentPath);
                    }
                }
                else {
                    validateTree(val, currentPath, violations);
                }
            }
        }
        else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                validateTree(node.get(i), path + "[" + i + "]", violations);
            }
        }
    }

    private static boolean isAllowedReaderSlot(String path)
    {
        return "job.content.reader.parameter.password".equals(path)
            || "job.content.reader.parameter.accessKey".equals(path);
    }

    private static boolean isAllowedWriterSlot(String path)
    {
        return "job.content.writer.parameter.password".equals(path);
    }

    private static void redactNode(JsonNode node)
    {
        if (node instanceof ObjectNode obj) {
            List<String> keysToRedact = new ArrayList<>();
            for (Map.Entry<String, JsonNode> entry : obj.properties()) {
                if (AuditSanitizer.isSensitiveKey(entry.getKey())) {
                    keysToRedact.add(entry.getKey());
                }
                else {
                    redactNode(entry.getValue());
                }
            }
            for (String key : keysToRedact) {
                obj.put(key, REDACTED);
            }
        }
        else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                redactNode(array.get(i));
            }
        }
    }

    private static boolean containsUnredacted(JsonNode node)
    {
        if (node instanceof ObjectNode obj) {
            for (Map.Entry<String, JsonNode> entry : obj.properties()) {
                if (AuditSanitizer.isSensitiveKey(entry.getKey())) {
                    JsonNode val = entry.getValue();
                    if (!val.isTextual() || !REDACTED.equals(val.asText())) {
                        return true;
                    }
                }
                else if (containsUnredacted(entry.getValue())) {
                    return true;
                }
            }
        }
        else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                if (containsUnredacted(array.get(i))) {
                    return true;
                }
            }
        }
        return false;
    }
}
