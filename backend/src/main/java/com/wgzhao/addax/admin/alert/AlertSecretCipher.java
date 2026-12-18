package com.wgzhao.addax.admin.alert;

import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.security.SecretCipher;
import com.wgzhao.addax.admin.security.SecretResourceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Thin JSON serialization wrapper over {@link SecretCipher} for alert channel configurations.
 *
 * <p>All cryptographic primitives, key validation, v2 envelope framing, and read-only legacy
 * {@code v1:} compatibility live in {@link SecretCipher}.</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AlertSecretCipher
{
    private final ObjectMapper objectMapper;
    private final SecretCipher secretCipher;

    public boolean isConfigured()
    {
        return secretCipher != null;
    }

    public String encrypt(JsonNode config)
    {
        try {
            String json = objectMapper.writeValueAsString(config);
            return secretCipher.encrypt(json);
        }
        catch (ApiException ex) {
            throw ex;
        }
        catch (Exception ex) {
            log.error("Failed to serialize alert channel config for encryption", ex);
            throw new ApiException(500, "告警通道配置加密失败");
        }
    }

    public JsonNode decrypt(String ciphertext)
    {
        return decrypt(ciphertext, null);
    }

    public JsonNode decrypt(String ciphertext, SecretResourceContext resource)
    {
        String json = secretCipher.decryptAlertConfig(ciphertext, resource);
        try {
            return objectMapper.readTree(json);
        }
        catch (Exception ex) {
            String label = resource == null ? "ALERT_CHANNEL" : resource.formatLabel();
            log.error("Decrypted alert channel config is not valid JSON for {}", label);
            throw new ApiException(500, "告警通道配置格式异常: " + label);
        }
    }
}
