package com.wgzhao.addax.admin.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Platform-wide AES-256-GCM encryption engine for source, target, and alert channel credentials.
 *
 * <p>Envelope format: {@code enc:v2:<keyFp>:<iv_b64>:<ct_with_tag_b64>}, where {@code <keyFp>} is
 * an 8-character lowercase hex fingerprint derived irreversibly from the derived key and bound as
 * GCM AAD ({@code "enc:v2:" + keyFp}) so version or fingerprint tampering fails closed.</p>
 */
@Component
@Slf4j
public class SecretCipher
{
    public static final int CURRENT_VERSION = 2;
    public static final String ENC_PREFIX = "enc:";
    public static final String V2_PREFIX = "enc:v2:";
    public static final String LEGACY_V1_PREFIX = "v1:";
    public static final int MIN_KEY_LENGTH = 32;
    public static final int MIN_DISTINCT_CHARS = 10;

    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int TAG_BYTES = TAG_BITS / 8;
    private static final Pattern KEY_FP_PATTERN = Pattern.compile("^[0-9a-f]{8}$");
    private static final List<String> PLACEHOLDER_MARKERS = List.of(
        "CHANGE_ME", "CHANGEME", "REPLACE_ME", "REPLACEME",
        "YOUR_SECRET", "YOUR-SECRET", "YOUR_KEY", "YOUR-KEY",
        "EXAMPLE", "PLACEHOLDER", "DEFAULT_KEY", "TODO"
    );
    private static final String CONFIG_GUIDANCE =
        "请使用 `openssl rand -base64 32`（或 `openssl rand -hex 32`）生成高熵随机密钥并注入环境变量 "
            + "ADDAX_SECRET_KEY，详见 docs/manual/install/04-config.md 与 docs/manual/install/05-upgrade.md";

    private final byte[] activeKey;
    private final String activeKeyFingerprint;
    private final byte[] previousKey;
    private final String previousKeyFingerprint;
    private final byte[] legacyAlertKey;
    private final byte[] legacyJwtFallbackKey;
    private final SecureRandom random = new SecureRandom();

    public enum SecretState
    {
        EMPTY,
        CURRENT_KEY,
        PREVIOUS_KEY,
        OTHER_KEY,
        LEGACY_V1,
        PLAINTEXT,
        INVALID_FORMAT
    }

    @Autowired
    public SecretCipher(Environment environment)
    {
        this(
            firstNonNull(environment.getProperty("addax.secret.key"), environment.getProperty("ADDAX_SECRET_KEY")),
            firstNonNull(environment.getProperty("addax.secret.previous-key"),
                environment.getProperty("ADDAX_SECRET_KEY_PREVIOUS")),
            environment.getProperty("ALERT_SECRET_KEY"),
            // Read only an explicit JWT_SECRET override (never the dev default in application.properties).
            environment.getProperty("JWT_SECRET")
        );
    }

    public SecretCipher(String activeRawKey, String previousRawKey, String legacyAlertRawKey, String legacyJwtRawKey)
    {
        String trimmedActive = normalize(activeRawKey);
        validateRawKey("ADDAX_SECRET_KEY", trimmedActive, true);
        this.activeKey = deriveV2Key(trimmedActive);
        this.activeKeyFingerprint = computeFingerprint(this.activeKey);

        String trimmedPrevious = normalize(previousRawKey);
        if (trimmedPrevious.isEmpty()) {
            this.previousKey = null;
            this.previousKeyFingerprint = null;
        }
        else {
            validateRawKey("ADDAX_SECRET_KEY_PREVIOUS", trimmedPrevious, false);
            byte[] candidatePrev = deriveV2Key(trimmedPrevious);
            if (MessageDigest.isEqual(this.activeKey, candidatePrev)) {
                String msg = "全局密钥配置错误 [KEY_INVALID]: 环境变量 ADDAX_SECRET_KEY_PREVIOUS 与 ADDAX_SECRET_KEY 相同。"
                    + "轮换期旧密钥必须与新主密钥不同；轮换完成后请清除 ADDAX_SECRET_KEY_PREVIOUS。"
                    + "详见 docs/manual/install/04-config.md 与 docs/manual/install/05-upgrade.md";
                log.error(msg);
                throw new SecretCryptoException(
                    SecretErrorCode.KEY_INVALID, null, null, null, CONFIG_GUIDANCE, msg);
            }
            this.previousKey = candidatePrev;
            this.previousKeyFingerprint = computeFingerprint(candidatePrev);
        }

        String trimmedLegacyAlert = normalize(legacyAlertRawKey);
        this.legacyAlertKey = trimmedLegacyAlert.isEmpty() ? null : deriveLegacyV1Key(trimmedLegacyAlert);

        String trimmedLegacyJwt = normalize(legacyJwtRawKey);
        this.legacyJwtFallbackKey = trimmedLegacyJwt.isEmpty() ? null : deriveLegacyV1Key(trimmedLegacyJwt);
    }

    public static SecretCipher fromRawKeys(
        String activeRawKey, String previousRawKey, String legacyAlertRawKey, String legacyJwtRawKey)
    {
        return new SecretCipher(activeRawKey, previousRawKey, legacyAlertRawKey, legacyJwtRawKey);
    }

    public String getActiveKeyFingerprint()
    {
        return activeKeyFingerprint;
    }

    public boolean isPreviousKeyConfigured()
    {
        return previousKey != null;
    }

    public String getPreviousKeyFingerprint()
    {
        return previousKeyFingerprint;
    }

    /**
     * Unconditionally encrypts any non-empty plaintext using the active v2 key with a fresh random IV.
     * Empty or null credentials pass through unchanged.
     */
    public String encrypt(String plaintext)
    {
        if (plaintext == null || plaintext.isEmpty()) {
            return plaintext;
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(activeKey, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aadBytes(activeKeyFingerprint));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return V2_PREFIX + activeKeyFingerprint
                + ":" + Base64.getEncoder().encodeToString(iv)
                + ":" + Base64.getEncoder().encodeToString(encrypted);
        }
        catch (Exception ex) {
            throw new SecretCryptoException(
                SecretErrorCode.CIPHERTEXT_CORRUPTED,
                null,
                "v2",
                activeKeyFingerprint,
                "请检查 JVM 加密组件配置并重试",
                "凭据加密失败（version=v2, keyFp=" + activeKeyFingerprint + "）",
                ex
            );
        }
    }

    /**
     * Decrypts source or target credentials. Accepts v2 envelopes and legacy plaintext values;
     * any malformed {@code enc:*} value fails closed instead of passing through as plaintext.
     */
    public String decrypt(String stored, SecretResourceContext resource)
    {
        if (stored == null || stored.isEmpty()) {
            return stored;
        }
        if (stored.startsWith(V2_PREFIX)) {
            return decryptV2(stored, resource);
        }
        if (stored.startsWith(ENC_PREFIX)) {
            throw corruptedException(resource, extractPrefixVersion(stored), null, null);
        }
        // Legacy pre-encryption plaintext value; compatible read until rotate-secrets --apply runs.
        return stored;
    }

    /**
     * Decrypts alert channel config JSON. Accepts {@code enc:v2:...} and read-only legacy {@code v1:...}.
     */
    public String decryptAlertConfig(String stored, SecretResourceContext resource)
    {
        if (stored == null || stored.isEmpty()) {
            throw corruptedException(resource, "empty", null, null);
        }
        if (stored.startsWith(V2_PREFIX)) {
            return decryptV2(stored, resource);
        }
        if (stored.startsWith(ENC_PREFIX)) {
            throw corruptedException(resource, extractPrefixVersion(stored), null, null);
        }
        if (stored.startsWith(LEGACY_V1_PREFIX)) {
            return decryptLegacyAlertV1(stored, resource);
        }
        throw corruptedException(resource, "unknown", null, null);
    }

    /**
     * Classifies a stored secret string purely by prefix/structure without calling {@code Cipher.doFinal}.
     */
    public SecretState classify(String stored, boolean alertChannel)
    {
        if (stored == null || stored.isEmpty()) {
            return SecretState.EMPTY;
        }
        if (stored.startsWith(V2_PREFIX)) {
            ParsedV2 parsed = tryParseV2(stored);
            if (parsed == null) {
                return SecretState.INVALID_FORMAT;
            }
            if (activeKeyFingerprint.equals(parsed.keyFp())) {
                return SecretState.CURRENT_KEY;
            }
            if (previousKeyFingerprint != null && previousKeyFingerprint.equals(parsed.keyFp())) {
                return SecretState.PREVIOUS_KEY;
            }
            return SecretState.OTHER_KEY;
        }
        if (stored.startsWith(ENC_PREFIX)) {
            return SecretState.INVALID_FORMAT;
        }
        if (alertChannel) {
            if (stored.startsWith(LEGACY_V1_PREFIX)) {
                return isStructurallyValidV1(stored) ? SecretState.LEGACY_V1 : SecretState.INVALID_FORMAT;
            }
            return SecretState.INVALID_FORMAT;
        }
        return SecretState.PLAINTEXT;
    }

    /**
     * Returns the 8-char hex fingerprint if {@code stored} is a syntactically valid {@code enc:v2:} envelope.
     */
    public String extractKeyFingerprint(String stored)
    {
        ParsedV2 parsed = tryParseV2(stored);
        return parsed == null ? null : parsed.keyFp();
    }

    private String decryptV2(String stored, SecretResourceContext resource)
    {
        ParsedV2 parsed = tryParseV2(stored);
        if (parsed == null) {
            throw corruptedException(resource, "v2", null, null);
        }
        byte[] key = selectV2Key(parsed.keyFp());
        if (key == null) {
            throw keyMismatchException(resource, "v2", parsed.keyFp());
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, parsed.iv()));
            cipher.updateAAD(aadBytes(parsed.keyFp()));
            byte[] plain = cipher.doFinal(parsed.ciphertext());
            return new String(plain, StandardCharsets.UTF_8);
        }
        catch (Exception ex) {
            throw corruptedException(resource, "v2", parsed.keyFp(), ex);
        }
    }

    private String decryptLegacyAlertV1(String stored, SecretResourceContext resource)
    {
        String[] parts = stored.split(":", -1);
        if (parts.length != 3 || !"v1".equals(parts[0])) {
            throw corruptedException(resource, "v1", null, null);
        }
        byte[] iv;
        byte[] ct;
        try {
            iv = Base64.getDecoder().decode(parts[1]);
            ct = Base64.getDecoder().decode(parts[2]);
        }
        catch (IllegalArgumentException ex) {
            throw corruptedException(resource, "v1", null, ex);
        }
        if (iv.length != IV_LENGTH || ct.length < TAG_BYTES) {
            throw corruptedException(resource, "v1", null, null);
        }

        if (legacyAlertKey != null) {
            String plain = tryDecryptLegacyV1(legacyAlertKey, iv, ct);
            if (plain != null) {
                log.warn("Read legacy v1 alert channel {} via ALERT_SECRET_KEY; run `rotate-secrets --apply` to migrate to enc:v2.",
                    formatResource(resource));
                return plain;
            }
            throw keyMismatchException(resource, "v1", "legacy-v1");
        }
        if (legacyJwtFallbackKey != null) {
            String plain = tryDecryptLegacyV1(legacyJwtFallbackKey, iv, ct);
            if (plain != null) {
                log.warn("Read legacy v1 alert channel {} via explicit JWT_SECRET fallback; "
                    + "run `rotate-secrets --apply` to migrate to enc:v2 and stop relying on JWT_SECRET.",
                    formatResource(resource));
                return plain;
            }
            throw keyMismatchException(resource, "v1", "legacy-v1");
        }
        throw keyMismatchException(resource, "v1", "legacy-v1");
    }

    private String tryDecryptLegacyV1(byte[] key, byte[] iv, byte[] ct)
    {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        }
        catch (Exception ex) {
            return null;
        }
    }

    private byte[] selectV2Key(String keyFp)
    {
        if (activeKeyFingerprint.equals(keyFp)) {
            return activeKey;
        }
        if (previousKey != null && previousKeyFingerprint.equals(keyFp)) {
            return previousKey;
        }
        return null;
    }

    private SecretCryptoException keyMismatchException(
        SecretResourceContext resource, String version, String keyFp)
    {
        String loaded = loadedFingerprintsSummary();
        String label = formatResource(resource);
        String guidance = "v1".equals(version)
            ? "请核对迁移过渡变量 ALERT_SECRET_KEY（或原 JWT_SECRET）后执行 `bin/service.sh rotate-secrets --apply` 迁移，或在界面重新保存通道配置"
            : "请核对 ADDAX_SECRET_KEY / 补配 ADDAX_SECRET_KEY_PREVIOUS 后执行 `bin/service.sh rotate-secrets --apply`，或在界面重新保存密码";
        String msg = "凭据解密失败 [KEY_MISMATCH]: " + label
            + "（密文版本=" + version + ", keyFp=" + keyFp + "；当前已加载指纹=" + loaded + "）。" + guidance;
        return new SecretCryptoException(
            SecretErrorCode.KEY_MISMATCH, resource, version, keyFp, guidance, msg);
    }

    private SecretCryptoException corruptedException(
        SecretResourceContext resource, String version, String keyFp, Throwable cause)
    {
        String label = formatResource(resource);
        String guidance = "请检查该记录是否被手工篡改，可在界面重新填写保存密码或按回滚流程从备份恢复";
        String fpPart = keyFp == null ? "" : ", keyFp=" + keyFp;
        String msg = "凭据密文损坏或格式非法 [CIPHERTEXT_CORRUPTED]: " + label
            + "（密文版本=" + version + fpPart + "）。" + guidance;
        return new SecretCryptoException(
            SecretErrorCode.CIPHERTEXT_CORRUPTED, resource, version, keyFp, guidance, msg, cause);
    }

    private String loadedFingerprintsSummary()
    {
        if (previousKeyFingerprint == null) {
            return "active=" + activeKeyFingerprint;
        }
        return "active=" + activeKeyFingerprint + ", previous=" + previousKeyFingerprint;
    }

    private static String formatResource(SecretResourceContext resource)
    {
        return resource == null ? "UNKNOWN" : resource.formatLabel();
    }

    private static void validateRawKey(String envName, String trimmedKey, boolean required)
    {
        if (trimmedKey.isEmpty()) {
            if (!required) {
                return;
            }
            String msg = "全局密钥配置错误 [KEY_NOT_CONFIGURED]: 环境变量 " + envName + " 未设置或为空。"
                + CONFIG_GUIDANCE;
            log.error(msg);
            throw new SecretCryptoException(
                SecretErrorCode.KEY_NOT_CONFIGURED, null, null, null, CONFIG_GUIDANCE, msg);
        }
        if (isPlaceholder(trimmedKey)) {
            String msg = "全局密钥配置错误 [KEY_INVALID]: 环境变量 " + envName
                + " 命中占位符模式，禁止使用示例或占位密钥启动。" + CONFIG_GUIDANCE;
            log.error(msg);
            throw new SecretCryptoException(
                SecretErrorCode.KEY_INVALID, null, null, null, CONFIG_GUIDANCE, msg);
        }
        if (trimmedKey.length() < MIN_KEY_LENGTH) {
            String msg = "全局密钥配置错误 [KEY_INVALID]: 环境变量 " + envName
                + " 长度不足（要求至少 " + MIN_KEY_LENGTH + " 个字符）。" + CONFIG_GUIDANCE;
            log.error(msg);
            throw new SecretCryptoException(
                SecretErrorCode.KEY_INVALID, null, null, null, CONFIG_GUIDANCE, msg);
        }
        if (isLowEntropy(trimmedKey)) {
            String msg = "全局密钥配置错误 [KEY_INVALID]: 环境变量 " + envName
                + " 为低熵弱密钥（禁止全相同字符、短周期重复模式或字符种类过少）。" + CONFIG_GUIDANCE;
            log.error(msg);
            throw new SecretCryptoException(
                SecretErrorCode.KEY_INVALID, null, null, null, CONFIG_GUIDANCE, msg);
        }
    }

    static boolean isPlaceholder(String value)
    {
        if (value.startsWith("<") && value.endsWith(">")) {
            return true;
        }
        String upper = value.toUpperCase(Locale.ROOT);
        for (String marker : PLACEHOLDER_MARKERS) {
            if (upper.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    static boolean isLowEntropy(String value)
    {
        long distinct = value.chars().distinct().count();
        if (distinct < MIN_DISTINCT_CHARS) {
            return true;
        }
        // Reject short repeating cycles such as "12345678901234567890..." with period <= 12.
        int maxPeriod = Math.min(12, value.length() / 2);
        for (int period = 1; period <= maxPeriod; period++) {
            if (isPeriodic(value, period)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPeriodic(String value, int period)
    {
        for (int i = period; i < value.length(); i++) {
            if (value.charAt(i) != value.charAt(i % period)) {
                return false;
            }
        }
        return true;
    }

    private static ParsedV2 tryParseV2(String stored)
    {
        if (stored == null || !stored.startsWith(V2_PREFIX)) {
            return null;
        }
        String[] parts = stored.split(":", -1);
        if (parts.length != 5 || !"enc".equals(parts[0]) || !"v2".equals(parts[1])) {
            return null;
        }
        String keyFp = parts[2];
        if (!KEY_FP_PATTERN.matcher(keyFp).matches()) {
            return null;
        }
        if (parts[3].isEmpty() || parts[4].isEmpty()) {
            return null;
        }
        try {
            byte[] iv = Base64.getDecoder().decode(parts[3]);
            byte[] ct = Base64.getDecoder().decode(parts[4]);
            if (iv.length != IV_LENGTH || ct.length < TAG_BYTES) {
                return null;
            }
            return new ParsedV2(keyFp, iv, ct);
        }
        catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean isStructurallyValidV1(String stored)
    {
        String[] parts = stored.split(":", -1);
        if (parts.length != 3 || !"v1".equals(parts[0]) || parts[1].isEmpty() || parts[2].isEmpty()) {
            return false;
        }
        try {
            byte[] iv = Base64.getDecoder().decode(parts[1]);
            byte[] ct = Base64.getDecoder().decode(parts[2]);
            return iv.length == IV_LENGTH && ct.length >= TAG_BYTES;
        }
        catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String extractPrefixVersion(String stored)
    {
        if (stored == null || !stored.startsWith(ENC_PREFIX)) {
            return "unknown";
        }
        String rest = stored.substring(ENC_PREFIX.length());
        int colon = rest.indexOf(':');
        String version = colon < 0 ? rest : rest.substring(0, colon);
        if (version.isEmpty() || version.length() > 16) {
            return "unknown";
        }
        return version;
    }

    static byte[] deriveV2Key(String trimmedRawKey)
    {
        return sha256(("addax-secret:v2:" + trimmedRawKey).getBytes(StandardCharsets.UTF_8));
    }

    static String computeFingerprint(byte[] derivedKey)
    {
        byte[] prefix = "addax-key-fp:v2:".getBytes(StandardCharsets.UTF_8);
        byte[] input = Arrays.copyOf(prefix, prefix.length + derivedKey.length);
        System.arraycopy(derivedKey, 0, input, prefix.length, derivedKey.length);
        return HexFormat.of().formatHex(sha256(input)).substring(0, 8);
    }

    static byte[] deriveLegacyV1Key(String trimmedLegacyKey)
    {
        return sha256(("addax-alert-config:" + trimmedLegacyKey).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] aadBytes(String keyFp)
    {
        return (V2_PREFIX + keyFp).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] sha256(byte[] input)
    {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        }
        catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static String normalize(String raw)
    {
        return raw == null ? "" : raw.trim();
    }

    private static String firstNonNull(String primary, String fallback)
    {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return fallback;
    }

    private record ParsedV2(String keyFp, byte[] iv, byte[] ciphertext)
    {
    }
}
