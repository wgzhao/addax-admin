package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.audit.AuditSanitizer;
import com.wgzhao.addax.admin.exception.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Two-layer defense against plaintext credentials in {@code reader_plugin_config} /
 * {@code writer_plugin_config}:
 * <ol>
 *   <li>Save-time recursive rejection ({@code 400 Bad Request}) reporting exact violating paths.</li>
 *   <li>Render-time reconciliation for pre-upgrade legacy rows using constant-time exact byte
 *       comparison ({@link MessageDigest#isEqual}) with zero side effects.</li>
 * </ol>
 */
@Component
@Slf4j
public class PluginConfigSecretValidator
{
    public static final String READER_ROOT = "reader_plugin_config";
    public static final String WRITER_ROOT = "writer_plugin_config";

    public void validateForSave(JsonNode readerPluginConfig, JsonNode writerPluginConfig)
    {
        List<String> violations = new ArrayList<>();
        collectSensitiveKeyPaths(readerPluginConfig, READER_ROOT, violations);
        collectSensitiveKeyPaths(writerPluginConfig, WRITER_ROOT, violations);
        if (!violations.isEmpty()) {
            throw new ApiException(400,
                "插件配置中包含禁止填写的敏感键 [" + String.join(", ", violations)
                    + "]：密码等敏感凭据只能填在采集源或目标端配置中");
        }
    }

    public List<String> findSensitiveKeyPaths(JsonNode config, String rootName)
    {
        List<String> paths = new ArrayList<>();
        collectSensitiveKeyPaths(config, rootName, paths);
        return paths;
    }

    public boolean hasSensitiveKeys(JsonNode readerPluginConfig, JsonNode writerPluginConfig)
    {
        return !findSensitiveKeyPaths(readerPluginConfig, READER_ROOT).isEmpty()
            || !findSensitiveKeyPaths(writerPluginConfig, WRITER_ROOT).isEmpty();
    }

    /**
     * Reconciles a legacy plugin config during job rendering without mutating the entity.
     *
     * <p>If a sensitive key's textual value matches {@code effectivePassword} byte-for-byte in
     * constant time (no trim, no case folding), it is a redundant copy and is omitted from the
     * returned working copy so the placeholder slot stays intact. Any mismatch (or absence of a
     * managed credential) throws {@link PluginSecretConflictException}.</p>
     */
    public JsonNode reconcileForRender(
        JsonNode pluginConfig,
        String rootName,
        String effectivePassword,
        long tableId,
        String tableLabel)
    {
        return reconcileForRender(pluginConfig, rootName, () -> effectivePassword, tableId, tableLabel);
    }

    /**
     * Lazy-decryption variant of {@link #reconcileForRender}: when {@code pluginConfig} contains
     * no sensitive keys, {@code effectivePasswordSupplier} is never invoked, so a corrupted source
     * or target ciphertext cannot break template rendering or {@code GET /tables/{id}/addax-job}
     * for tables that have clean plugin configs.
     */
    public JsonNode reconcileForRender(
        JsonNode pluginConfig,
        String rootName,
        Supplier<String> effectivePasswordSupplier,
        long tableId,
        String tableLabel)
    {
        if (pluginConfig == null || pluginConfig.isNull()) {
            return pluginConfig;
        }
        if (findSensitiveKeyPaths(pluginConfig, rootName).isEmpty()) {
            return pluginConfig;
        }
        String effectivePassword = effectivePasswordSupplier == null ? null : effectivePasswordSupplier.get();
        JsonNode copy = pluginConfig.deepCopy();
        List<String> ignoredPaths = new ArrayList<>();
        List<String> conflictPaths = new ArrayList<>();
        reconcileNode(copy, rootName, effectivePassword, ignoredPaths, conflictPaths);

        if (!conflictPaths.isEmpty()) {
            log.warn("Rejected job template render for tid={} ({}) due to conflicting legacy sensitive plugin keys: {}",
                tableId, tableLabel, conflictPaths);
            throw new PluginSecretConflictException(tableId, tableLabel, conflictPaths);
        }
        if (!ignoredPaths.isEmpty()) {
            log.warn("Ignored redundant legacy sensitive plugin keys matching managed credential for tid={} ({}): {}. "
                + "Remove these keys from plugin config and save the table.",
                tableId, tableLabel, ignoredPaths);
        }
        return copy;
    }

    private void reconcileNode(
        JsonNode node,
        String prefix,
        String effectivePassword,
        List<String> ignoredPaths,
        List<String> conflictPaths)
    {
        if (node instanceof ObjectNode obj) {
            List<String> toRemove = new ArrayList<>();
            for (Map.Entry<String, JsonNode> entry : obj.properties()) {
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                String path = prefix + "." + key;
                if (AuditSanitizer.isSensitiveKey(key)) {
                    if (matchesEffectivePassword(val, effectivePassword)) {
                        ignoredPaths.add(path);
                        toRemove.add(key);
                    }
                    else {
                        conflictPaths.add(path);
                    }
                }
                else {
                    reconcileNode(val, path, effectivePassword, ignoredPaths, conflictPaths);
                }
            }
            for (String key : toRemove) {
                obj.remove(key);
            }
        }
        else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                reconcileNode(array.get(i), prefix + "[" + i + "]", effectivePassword, ignoredPaths, conflictPaths);
            }
        }
    }

    private static boolean matchesEffectivePassword(JsonNode value, String effectivePassword)
    {
        if (effectivePassword == null || effectivePassword.isEmpty()) {
            return false;
        }
        if (value == null || !value.isTextual()) {
            return false;
        }
        byte[] actual = value.asText().getBytes(StandardCharsets.UTF_8);
        byte[] expected = effectivePassword.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(actual, expected);
    }

    private static void collectSensitiveKeyPaths(JsonNode node, String prefix, List<String> out)
    {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.properties().iterator();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                String key = entry.getKey();
                String path = prefix + "." + key;
                if (AuditSanitizer.isSensitiveKey(key)) {
                    out.add(path);
                }
                else {
                    collectSensitiveKeyPaths(entry.getValue(), path, out);
                }
            }
        }
        else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectSensitiveKeyPaths(node.get(i), prefix + "[" + i + "]", out);
            }
        }
    }
}
