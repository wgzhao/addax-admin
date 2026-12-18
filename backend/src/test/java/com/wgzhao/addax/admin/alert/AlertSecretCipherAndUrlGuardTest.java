package com.wgzhao.addax.admin.alert;

import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.security.SecretCipher;
import com.wgzhao.addax.admin.security.SecretResourceContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlertSecretCipherAndUrlGuardTest
{
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AlertUrlGuard urlGuard = new AlertUrlGuard();

    private static final String KEY_A = "kA9mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT";
    private static final String KEY_B = "kB4pT7nV3wM9qR6xZ2kJ5dH8cG1fS0aE7yU3bN9vC6mL4jQ";

    @Test
    void secretCipherRoundTripsWithRandomIvAndSupportsLegacyV1ReadOnlyCompatibility() throws Exception
    {
        SecretCipher primaryCipher = SecretCipher.fromRawKeys(KEY_A, null, "legacy-alert-key", null);
        AlertSecretCipher primary = new AlertSecretCipher(objectMapper, primaryCipher);
        assertTrue(primary.isConfigured());

        JsonNode config = objectMapper.readTree("{\"webhook\":\"https://example.com\",\"token\":\"s3cr3t\"}");
        String first = primary.encrypt(config);
        String second = primary.encrypt(config);

        assertTrue(first.startsWith("enc:v2:" + primaryCipher.getActiveKeyFingerprint() + ":"));
        // Random 12-byte GCM IV ensures identical payloads never produce identical ciphertexts.
        assertNotEquals(first, second);
        assertEquals(config, primary.decrypt(first));
        assertEquals(config, primary.decrypt(second));

        // Legacy v1 ciphertext produced under ALERT_SECRET_KEY remains readable for migration.
        String legacyV1Alert = encryptLegacyV1(objectMapper.writeValueAsString(config), "legacy-alert-key");
        assertEquals(config, primary.decrypt(legacyV1Alert, SecretResourceContext.of("ALERT_CHANNEL", 1L, "ops")));

        // Legacy v1 ciphertext produced under explicit JWT_SECRET fallback remains readable when ALERT_SECRET_KEY is absent.
        AlertSecretCipher jwtFallback = new AlertSecretCipher(
            objectMapper, SecretCipher.fromRawKeys(KEY_A, null, "", "legacy-jwt-secret"));
        String legacyV1Jwt = encryptLegacyV1(objectMapper.writeValueAsString(config), "legacy-jwt-secret");
        assertEquals(config, jwtFallback.decrypt(legacyV1Jwt, SecretResourceContext.of("ALERT_CHANNEL", 2L, "ops")));
    }

    @Test
    void secretCipherRejectsWrongKeyMalformedAndTamperedCiphertext() throws Exception
    {
        JsonNode config = objectMapper.readTree("{\"k\":\"v\"}");

        AlertSecretCipher writer = new AlertSecretCipher(objectMapper, SecretCipher.fromRawKeys(KEY_A, null, null, null));
        AlertSecretCipher wrongReader = new AlertSecretCipher(objectMapper, SecretCipher.fromRawKeys(KEY_B, null, null, null));
        String ciphertext = writer.encrypt(config);

        assertEquals(500, assertThrows(ApiException.class, () -> wrongReader.decrypt(ciphertext)).getCode());
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt("enc:v9:deadbeef:abc:def")).getCode());
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt("not-a-valid-envelope")).getCode());
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt(null)).getCode());

        // Flip a character in the encrypted payload to verify GCM authentication tag fails.
        String tampered = ciphertext.substring(0, ciphertext.length() - 2)
            + (ciphertext.endsWith("AA") ? "BB" : "AA");
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt(tampered)).getCode());
    }

    private static String encryptLegacyV1(String json, String rawKey) throws Exception
    {
        byte[] key = MessageDigest.getInstance("SHA-256")
            .digest(("addax-alert-config:" + rawKey).getBytes(StandardCharsets.UTF_8));
        byte[] iv = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal(json.getBytes(StandardCharsets.UTF_8));
        return "v1:" + Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(ct);
    }

    @Test
    void urlGuardEnforcesVendorHostsHttpsAndNoCredentialsForImChannels()
    {
        // Pass allowPrivateNetwork=true on happy paths to keep unit tests free of live DNS queries.
        assertDoesNotThrow(() -> urlGuard.validate(
            "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abc", AlertChannelType.WECOM, true));
        assertDoesNotThrow(() -> urlGuard.validate(
            "https://oapi.dingtalk.com/robot/send?access_token=abc", AlertChannelType.DINGTALK, true));
        assertDoesNotThrow(() -> urlGuard.validate(
            "https://open.feishu.cn/open-apis/bot/v2/hook/abc", AlertChannelType.FEISHU, true));

        assertThrows(IllegalArgumentException.class, () -> urlGuard.validate(
            "http://qyapi.weixin.qq.com/cgi-bin/webhook/send", AlertChannelType.WECOM, false));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validate(
            "https://evil.example.com/cgi-bin/webhook/send", AlertChannelType.WECOM, true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validate(
            "https://user:pass@oapi.dingtalk.com/robot/send", AlertChannelType.DINGTALK, true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validate(
            "   ", AlertChannelType.FEISHU, true));
    }

    @Test
    void urlGuardBlocksPrivateWebhookAndValidatesSmtpHostShape()
    {
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateWebhook("ftp://example.com/hook", true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateWebhook("https://u:p@1.1.1.1/hook", true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateWebhook("http://127.0.0.1:8080/hook", false));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateWebhook("http://169.254.169.254/latest", false));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateWebhook("http://10.0.0.5/hook", false));

        // Explicit opt-in allows corporate private webhooks and public IPs work without opt-in.
        assertDoesNotThrow(() -> urlGuard.validateWebhook("http://10.0.0.5/hook", true));
        assertDoesNotThrow(() -> urlGuard.validateWebhook("https://8.8.8.8/hook", false));

        // SMTP host validation rejects URLs, embedded ports, whitespace, and private IPs unless opted in.
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateSmtpHost("", true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateSmtpHost("smtp.example.com:587", true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateSmtpHost("https://smtp.example.com", true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateSmtpHost("smtp example.com", true));
        assertThrows(IllegalArgumentException.class, () -> urlGuard.validateSmtpHost("192.168.1.25", false));
        assertDoesNotThrow(() -> urlGuard.validateSmtpHost("192.168.1.25", true));
        assertDoesNotThrow(() -> urlGuard.validateSmtpHost("[2001:4860:4860::8888]", false));
    }

    @Test
    void isBlockedCoversPrivateLoopbackCgnatBenchmarkIpv6AndAllowsPublicAddresses() throws Exception
    {
        // Blocked IPv4 ranges
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {0, 0, 0, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {127, 0, 0, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {10, 1, 2, 3})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {(byte) 172, 16, 0, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {(byte) 192, (byte) 168, 1, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {(byte) 169, (byte) 254, (byte) 169, (byte) 254})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {100, 64, 0, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {100, 127, (byte) 255, (byte) 254})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {(byte) 192, 0, 0, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {(byte) 198, 18, 0, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {(byte) 198, 19, 0, 1})));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {(byte) 240, 0, 0, 1})));

        // Blocked IPv6: loopback, unique local fc00::/7, IPv4-mapped loopback ::ffff:127.0.0.1
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByName("::1")));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByName("fc00::1")));
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByName("fd12:3456::1")));
        byte[] mappedLoopback = new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 127, 0, 0, 1};
        assertTrue(AlertUrlGuard.isBlocked(InetAddress.getByAddress(mappedLoopback)));

        // Allowed public boundaries (outside CGNAT 100.64/10 and standard public IPs)
        assertFalse(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {100, 63, (byte) 255, (byte) 255})));
        assertFalse(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {100, (byte) 128, 0, 1})));
        assertFalse(AlertUrlGuard.isBlocked(InetAddress.getByAddress(new byte[] {8, 8, 8, 8})));
        assertFalse(AlertUrlGuard.isBlocked(InetAddress.getByName("2606:4700:4700::1111")));
    }
}
