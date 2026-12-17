package com.wgzhao.addax.admin.alert;

import com.wgzhao.addax.admin.exception.ApiException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;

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

    @Test
    void secretCipherRoundTripsWithRandomIvAndFallsBackToJwtSecret() throws Exception
    {
        AlertSecretCipher primary = new AlertSecretCipher(objectMapper, "primary-alert-key", "jwt-key");
        assertTrue(primary.isConfigured());

        JsonNode config = objectMapper.readTree("{\"webhook\":\"https://example.com\",\"token\":\"s3cr3t\"}");
        String first = primary.encrypt(config);
        String second = primary.encrypt(config);

        assertTrue(first.startsWith("v1:"));
        // Random 12-byte GCM IV ensures identical payloads never produce identical ciphertexts.
        assertNotEquals(first, second);
        assertEquals(config, primary.decrypt(first));
        assertEquals(config, primary.decrypt(second));

        AlertSecretCipher fallback = new AlertSecretCipher(objectMapper, "  ", "jwt-fallback-secret");
        assertTrue(fallback.isConfigured());
        String fallbackCipher = fallback.encrypt(config);
        assertEquals(config, fallback.decrypt(fallbackCipher));
    }

    @Test
    void secretCipherRejectsMissingKeyWrongKeyMalformedAndTamperedCiphertext() throws Exception
    {
        AlertSecretCipher unconfigured = new AlertSecretCipher(objectMapper, "", "");
        assertFalse(unconfigured.isConfigured());
        JsonNode config = objectMapper.readTree("{\"k\":\"v\"}");

        ApiException noKey = assertThrows(ApiException.class, () -> unconfigured.encrypt(config));
        assertEquals(500, noKey.getCode());

        AlertSecretCipher writer = new AlertSecretCipher(objectMapper, "key-A", "");
        AlertSecretCipher wrongReader = new AlertSecretCipher(objectMapper, "key-B", "");
        String ciphertext = writer.encrypt(config);

        assertEquals(500, assertThrows(ApiException.class, () -> wrongReader.decrypt(ciphertext)).getCode());
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt("v2:abc:def")).getCode());
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt("not-a-valid-envelope")).getCode());
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt(null)).getCode());

        // Flip a character in the encrypted payload to verify GCM authentication tag fails.
        String tampered = ciphertext.substring(0, ciphertext.length() - 2)
            + (ciphertext.endsWith("AA") ? "BB" : "AA");
        assertEquals(500, assertThrows(ApiException.class, () -> writer.decrypt(tampered)).getCode());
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
