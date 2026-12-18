package com.wgzhao.addax.admin.security;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretCipherTest
{
    private static final String KEY_1 = "t9K4mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT";
    private static final String KEY_2 = "pQ7nV3wM9rX6zK2jH5dG8fS1aE4yU0bN9cL3mW6tR8vP2xJ";

    @Test
    void roundTripsV2WithRandomIvAndAadProtection()
    {
        SecretCipher cipher = SecretCipher.fromRawKeys(KEY_1, null, null, null);
        assertTrue(cipher.getActiveKeyFingerprint().matches("^[0-9a-f]{8}$"));
        assertFalse(cipher.isPreviousKeyConfigured());

        String ct1 = cipher.encrypt("My$ecret!Pass");
        String ct2 = cipher.encrypt("My$ecret!Pass");
        assertTrue(ct1.startsWith("enc:v2:" + cipher.getActiveKeyFingerprint() + ":"));
        assertNotEquals(ct1, ct2);

        SecretResourceContext ctx = SecretResourceContext.of("ETL_SOURCE", 12, "核心交易库");
        assertEquals("My$ecret!Pass", cipher.decrypt(ct1, ctx));
        assertEquals("My$ecret!Pass", cipher.decrypt(ct2, ctx));

        // Even a plaintext literally starting with "enc:" is encrypted unconditionally on write.
        String literalEnc = cipher.encrypt("enc:looks-like-prefix");
        assertTrue(literalEnc.startsWith("enc:v2:"));
        assertEquals("enc:looks-like-prefix", cipher.decrypt(literalEnc, ctx));

        // Null and empty strings pass through untouched.
        assertNull(cipher.encrypt(null));
        assertEquals("", cipher.encrypt(""));
        assertNull(cipher.decrypt(null, ctx));
        assertEquals("", cipher.decrypt("", ctx));

        // Legacy plaintext without enc: prefix remains readable.
        assertEquals("legacy-plain-pass", cipher.decrypt("legacy-plain-pass", ctx));
    }

    @Test
    void failsClosedOnTamperedFingerprintCiphertextOrUnknownEncVersion()
    {
        SecretCipher cipher1 = SecretCipher.fromRawKeys(KEY_1, KEY_2, null, null);
        String ct = cipher1.encrypt("SensitiveValue123");
        SecretResourceContext ctx = SecretResourceContext.of("ETL_TARGET", 3L, "ODS-Doris");

        // Swapping keyFp from active to previous triggers AAD verification failure -> CIPHERTEXT_CORRUPTED.
        String swappedFp = ct.replace(cipher1.getActiveKeyFingerprint(), cipher1.getPreviousKeyFingerprint());
        SecretCryptoException aadFail = assertThrows(SecretCryptoException.class, () -> cipher1.decrypt(swappedFp, ctx));
        assertEquals(SecretErrorCode.CIPHERTEXT_CORRUPTED, aadFail.getErrorCode());
        assertTrue(aadFail.getMessage().contains("ETL_TARGET#3 (ODS-Doris)"));
        assertFalse(aadFail.getMessage().contains("SensitiveValue123"));
        assertFalse(aadFail.getMessage().contains(KEY_1));

        // Flipping ciphertext bytes fails GCM authentication tag.
        String flipped = ct.substring(0, ct.length() - 2) + (ct.endsWith("AA") ? "BB" : "AA");
        SecretCryptoException tagFail = assertThrows(SecretCryptoException.class, () -> cipher1.decrypt(flipped, ctx));
        assertEquals(SecretErrorCode.CIPHERTEXT_CORRUPTED, tagFail.getErrorCode());

        // Unknown enc:v9 envelope must never fall through as plaintext.
        SecretCryptoException unknownVer = assertThrows(
            SecretCryptoException.class, () -> cipher1.decrypt("enc:v9:deadbeef:abc:def", ctx));
        assertEquals(SecretErrorCode.CIPHERTEXT_CORRUPTED, unknownVer.getErrorCode());
    }

    @Test
    void supportsDualKeyRotationAndReportsKeyMismatchWithActionableMetadataOnly()
    {
        SecretCipher oldCipher = SecretCipher.fromRawKeys(KEY_1, null, null, null);
        String oldCt = oldCipher.encrypt("RotateMe!42");

        SecretCipher rotatingCipher = SecretCipher.fromRawKeys(KEY_2, KEY_1, null, null);
        assertTrue(rotatingCipher.isPreviousKeyConfigured());
        assertEquals(oldCipher.getActiveKeyFingerprint(), rotatingCipher.getPreviousKeyFingerprint());
        assertEquals(SecretCipher.SecretState.PREVIOUS_KEY, rotatingCipher.classify(oldCt, false));

        SecretResourceContext ctx = SecretResourceContext.of("ETL_SOURCE", 7, "CRM核心库");
        assertEquals("RotateMe!42", rotatingCipher.decrypt(oldCt, ctx));

        SecretCipher newOnlyCipher = SecretCipher.fromRawKeys(KEY_2, null, null, null);
        assertEquals(SecretCipher.SecretState.OTHER_KEY, newOnlyCipher.classify(oldCt, false));
        SecretCryptoException mismatch = assertThrows(
            SecretCryptoException.class, () -> newOnlyCipher.decrypt(oldCt, ctx));
        assertEquals(SecretErrorCode.KEY_MISMATCH, mismatch.getErrorCode());
        assertTrue(mismatch.getMessage().contains("ETL_SOURCE#7 (CRM核心库)"));
        assertTrue(mismatch.getMessage().contains(oldCipher.getActiveKeyFingerprint()));
        assertTrue(mismatch.getMessage().contains(newOnlyCipher.getActiveKeyFingerprint()));
        assertFalse(mismatch.getMessage().contains("RotateMe!42"));
        assertFalse(mismatch.getMessage().contains(KEY_1));
        assertFalse(mismatch.getMessage().contains(KEY_2));
    }

    @Test
    void supportsLegacyV1AlertReadOnlyViaAlertKeyAndExplicitJwtFallback() throws Exception
    {
        String legacyPayload = "{\"webhook\":\"https://qyapi.weixin.qq.com/hook\"}";
        String ctByAlertKey = encryptLegacyV1(legacyPayload, "old-alert-secret");
        String ctByJwt = encryptLegacyV1(legacyPayload, "old-jwt-secret");
        SecretResourceContext ctx = SecretResourceContext.of("ALERT_CHANNEL", 5L, "运维企微群");

        SecretCipher withAlertKey = SecretCipher.fromRawKeys(KEY_1, null, "old-alert-secret", "old-jwt-secret");
        assertEquals(SecretCipher.SecretState.LEGACY_V1, withAlertKey.classify(ctByAlertKey, true));
        assertEquals(legacyPayload, withAlertKey.decryptAlertConfig(ctByAlertKey, ctx));

        SecretCipher withJwtFallback = SecretCipher.fromRawKeys(KEY_1, null, "", "old-jwt-secret");
        assertEquals(legacyPayload, withJwtFallback.decryptAlertConfig(ctByJwt, ctx));

        SecretCipher noLegacyKey = SecretCipher.fromRawKeys(KEY_1, null, "", "");
        SecretCryptoException missingLegacy = assertThrows(
            SecretCryptoException.class, () -> noLegacyKey.decryptAlertConfig(ctByAlertKey, ctx));
        assertEquals(SecretErrorCode.KEY_MISMATCH, missingLegacy.getErrorCode());
        assertTrue(missingLegacy.getMessage().contains("ALERT_CHANNEL#5 (运维企微群)"));
    }

    @Test
    void failsClosedAtStartupOnMissingPlaceholderShortLowEntropyOrDuplicateKeys()
    {
        SecretCryptoException missing = assertThrows(
            SecretCryptoException.class, () -> SecretCipher.fromRawKeys("", null, null, null));
        assertEquals(SecretErrorCode.KEY_NOT_CONFIGURED, missing.getErrorCode());
        assertTrue(missing.getMessage().contains("ADDAX_SECRET_KEY"));
        assertTrue(missing.getMessage().contains("openssl rand -base64 32"));
        assertTrue(missing.getMessage().contains("docs/manual/install/04-config.md"));

        String placeholderKey = "CHANGE_ME_RUN_openssl_rand_-base64_32_x9K2mQ8";
        SecretCryptoException placeholder = assertThrows(
            SecretCryptoException.class, () -> SecretCipher.fromRawKeys(placeholderKey, null, null, null));
        assertEquals(SecretErrorCode.KEY_INVALID, placeholder.getErrorCode());
        assertFalse(placeholder.getMessage().contains(placeholderKey));

        String shortKey = "aB3dE6gH9jK2mN5pQ8rS1tU4";
        SecretCryptoException tooShort = assertThrows(
            SecretCryptoException.class, () -> SecretCipher.fromRawKeys(shortKey, null, null, null));
        assertEquals(SecretErrorCode.KEY_INVALID, tooShort.getErrorCode());
        assertFalse(tooShort.getMessage().contains(shortKey));

        String repeatedAllSame = "a".repeat(48);
        assertEquals(SecretErrorCode.KEY_INVALID, assertThrows(
            SecretCryptoException.class, () -> SecretCipher.fromRawKeys(repeatedAllSame, null, null, null))
            .getErrorCode());

        String periodic = "1234567890ab".repeat(4);
        assertEquals(SecretErrorCode.KEY_INVALID, assertThrows(
            SecretCryptoException.class, () -> SecretCipher.fromRawKeys(periodic, null, null, null))
            .getErrorCode());

        String lowDistinct = "abcdefghij".substring(0, 8).repeat(5);
        assertEquals(SecretErrorCode.KEY_INVALID, assertThrows(
            SecretCryptoException.class, () -> SecretCipher.fromRawKeys(lowDistinct, null, null, null))
            .getErrorCode());

        SecretCryptoException duplicatePrev = assertThrows(
            SecretCryptoException.class, () -> SecretCipher.fromRawKeys(KEY_1, KEY_1, null, null));
        assertEquals(SecretErrorCode.KEY_INVALID, duplicatePrev.getErrorCode());
        assertFalse(duplicatePrev.getMessage().contains(KEY_1));
    }

    private static String encryptLegacyV1(String json, String rawKey) throws Exception
    {
        byte[] key = MessageDigest.getInstance("SHA-256")
            .digest(("addax-alert-config:" + rawKey).getBytes(StandardCharsets.UTF_8));
        byte[] iv = new byte[] {11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22};
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal(json.getBytes(StandardCharsets.UTF_8));
        return "v1:" + Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(ct);
    }
}
