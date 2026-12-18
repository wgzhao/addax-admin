package com.wgzhao.addax.admin.security;

import com.mongodb.ConnectionString;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.service.source.SourceRef;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static com.wgzhao.addax.admin.common.Constants.DORIS_TARGET_TYPES;
import static com.wgzhao.addax.admin.common.Constants.HDFS_TARGET_TYPES;

/**
 * Single legal credential encryption/decryption and managed-field guard entry point for sources and targets.
 *
 * <p>All adapters, controllers, health checks, and execution pipelines must obtain plaintext passwords
 * through this service instead of reading raw entity columns directly.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CredentialCipherService
{
    public static final String MSG_CREATE_PASSWORD_REQUIRED = "新建时必须填写密码";
    public static final String MSG_MANAGED_FIELD_CHANGED = "地址或账号已变更，请重新输入密码后再保存/测试";

    private final SecretCipher secretCipher;
    private final ObjectMapper objectMapper;

    public record PasswordResolution(String persistedValue, boolean passwordChanged)
    {
    }

    public record TargetConfigResolution(String persistedConnectConfig, boolean passwordChanged)
    {
    }

    public SecretCipher cipher()
    {
        return secretCipher;
    }

    public boolean hasStoredPassword(String stored)
    {
        return stored != null && !stored.isEmpty();
    }

    public boolean hasStoredTargetPassword(String connectConfigJson)
    {
        String raw = extractRawTargetPassword(connectConfigJson);
        return raw != null && !raw.isEmpty();
    }

    public String encryptSourcePassword(String plaintext)
    {
        return secretCipher.encrypt(plaintext);
    }

    public String decryptSourcePassword(EtlSource source)
    {
        if (source == null) {
            return null;
        }
        return secretCipher.decrypt(
            source.getPass(),
            SecretResourceContext.of("ETL_SOURCE", source.getId(), source.getName())
        );
    }

    public String decryptSourcePassword(VwEtlTableWithSource table)
    {
        if (table == null) {
            return null;
        }
        return secretCipher.decrypt(
            table.getPass(),
            SecretResourceContext.of("ETL_SOURCE", table.getSid(), table.getName())
        );
    }

    public SourceRef toDecryptedSourceRef(EtlSource source)
    {
        if (source == null) {
            return null;
        }
        return new SourceRef(
            source.getId(),
            source.getDbType(),
            source.getUrl(),
            source.getUsername(),
            decryptSourcePassword(source),
            source.getConnectConfig()
        );
    }

    public SourceRef toDecryptedSourceRef(VwEtlTableWithSource table)
    {
        if (table == null) {
            return null;
        }
        return new SourceRef(
            table.getSid(),
            table.getDbType(),
            table.getUrl(),
            table.getUsername(),
            decryptSourcePassword(table),
            table.getConnectConfig()
        );
    }

    public String decryptTargetPassword(EtlTarget target, String rawPassword)
    {
        SecretResourceContext ctx = target == null
            ? SecretResourceContext.of("ETL_TARGET", null, "")
            : SecretResourceContext.of("ETL_TARGET", target.getId(), target.getName());
        return secretCipher.decrypt(rawPassword, ctx);
    }

    public String extractTargetPasswordPlain(EtlTarget target)
    {
        if (target == null) {
            return "";
        }
        String raw = extractRawTargetPassword(target.getConnectConfig());
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return decryptTargetPassword(target, raw);
    }

    /**
     * Removes the {@code password} key from a target's {@code connect_config} JSON for admin API views.
     */
    public String stripTargetPassword(String connectConfigJson)
    {
        if (connectConfigJson == null || connectConfigJson.isBlank()) {
            return connectConfigJson;
        }
        try {
            JsonNode parsed = objectMapper.readTree(connectConfigJson);
            if (!(parsed instanceof ObjectNode obj)) {
                return "{}";
            }
            ObjectNode copy = obj.deepCopy();
            copy.remove("password");
            return objectMapper.writeValueAsString(copy);
        }
        catch (Exception ex) {
            log.warn("Failed to strip password from target connectConfig: {}", ex.getMessage());
            return "{}";
        }
    }

    public String resolvePasswordForSourceCreate(EtlSource source)
    {
        return resolvePasswordForSourceCreate(source == null ? null : source.getPass());
    }

    public String resolvePasswordForSourceCreate(String rawPass)
    {
        if (EtlSource.PASS_SENTINEL.equals(rawPass)) {
            throw new ApiException(400, MSG_CREATE_PASSWORD_REQUIRED);
        }
        if (rawPass == null || rawPass.isEmpty()) {
            return rawPass;
        }
        return secretCipher.encrypt(rawPass);
    }

    public PasswordResolution resolvePasswordForSourceUpdate(EtlSource existing, EtlSource incoming)
    {
        boolean existingHasPass = hasStoredPassword(existing.getPass());
        String incomingRaw = incoming.getPass();
        boolean newPassProvided = isNewPlainPassword(incomingRaw);

        if (!newPassProvided) {
            if (existingHasPass && hasSourceManagedFieldsChanged(existing, SourceRef.of(incoming))) {
                throw new ApiException(400, MSG_MANAGED_FIELD_CHANGED);
            }
            return new PasswordResolution(existing.getPass(), false);
        }
        boolean passwordChanged = isSourcePasswordChanged(existing, incomingRaw);
        return new PasswordResolution(secretCipher.encrypt(incomingRaw), passwordChanged);
    }

    public String resolvePasswordForSourceTestConnect(EtlSource existingOrNull, SourceRef incomingRef)
    {
        String raw = incomingRef.password();
        if (existingOrNull == null) {
            if (EtlSource.PASS_SENTINEL.equals(raw)) {
                throw new ApiException(400, MSG_CREATE_PASSWORD_REQUIRED);
            }
            return raw;
        }
        boolean existingHasPass = hasStoredPassword(existingOrNull.getPass());
        boolean newPassProvided = isNewPlainPassword(raw);
        if (!newPassProvided) {
            if (existingHasPass && hasSourceManagedFieldsChanged(existingOrNull, incomingRef)) {
                throw new ApiException(400, MSG_MANAGED_FIELD_CHANGED);
            }
            return existingHasPass ? decryptSourcePassword(existingOrNull) : "";
        }
        return raw;
    }

    public String prepareTargetConnectConfigForCreate(EtlTarget target)
    {
        return prepareTargetConnectConfigForCreate(target == null ? null : target.getConnectConfig());
    }

    public String prepareTargetConnectConfigForCreate(String connectConfigJson)
    {
        if (connectConfigJson == null || connectConfigJson.isBlank()) {
            return connectConfigJson;
        }
        ObjectNode obj = parseConnectConfigObject(connectConfigJson);
        String rawPassword = textOrNull(obj.get("password"));
        if (EtlSource.PASS_SENTINEL.equals(rawPassword)) {
            throw new ApiException(400, MSG_CREATE_PASSWORD_REQUIRED);
        }
        if (rawPassword != null && !rawPassword.isEmpty()) {
            obj.put("password", secretCipher.encrypt(rawPassword));
        }
        return writeJson(obj);
    }

    public TargetConfigResolution prepareTargetConnectConfigForUpdate(EtlTarget existing, EtlTarget incoming)
    {
        String incomingJson = incoming.getConnectConfig();
        if (incomingJson == null || incomingJson.isBlank()) {
            if (hasStoredTargetPassword(existing.getConnectConfig())) {
                throw new ApiException(400, MSG_MANAGED_FIELD_CHANGED);
            }
            return new TargetConfigResolution(incomingJson, false);
        }
        ObjectNode incomingObj = parseConnectConfigObject(incomingJson);
        String incomingRawPass = textOrNull(incomingObj.get("password"));
        String existingStoredPass = extractRawTargetPassword(existing.getConnectConfig());
        boolean existingHasPass = existingStoredPass != null && !existingStoredPass.isEmpty();

        if (!isNewPlainPassword(incomingRawPass)) {
            if (existingHasPass && hasTargetManagedFieldsChanged(existing, incoming)) {
                throw new ApiException(400, MSG_MANAGED_FIELD_CHANGED);
            }
            if (existingHasPass) {
                incomingObj.put("password", existingStoredPass);
            }
            else {
                incomingObj.put("password", "");
            }
            return new TargetConfigResolution(writeJson(incomingObj), false);
        }

        boolean passwordChanged = isTargetPasswordChanged(existing, incomingRawPass);
        incomingObj.put("password", secretCipher.encrypt(incomingRawPass));
        return new TargetConfigResolution(writeJson(incomingObj), passwordChanged);
    }

    /**
     * Produces a detached copy of the incoming target form payload for form-based test-connect and
     * health-check endpoints, enforcing managed-field guards and encrypting any resolved password so
     * adapters always pass through the single decryption entry point (even if the user typed a literal
     * password starting with {@code enc:}).
     */
    public EtlTarget resolveTargetForFormCheck(EtlTarget existingOrNull, EtlTarget incoming)
    {
        if (incoming == null) {
            throw new ApiException(400, "Target payload is empty");
        }
        String incomingJson = incoming.getConnectConfig();
        ObjectNode incomingObj = (incomingJson == null || incomingJson.isBlank())
            ? objectMapper.createObjectNode()
            : parseConnectConfigObject(incomingJson);
        String incomingRawPass = textOrNull(incomingObj.get("password"));

        if (existingOrNull == null) {
            if (EtlSource.PASS_SENTINEL.equals(incomingRawPass)) {
                throw new ApiException(400, MSG_CREATE_PASSWORD_REQUIRED);
            }
            if (incomingRawPass != null && !incomingRawPass.isEmpty()) {
                incomingObj.put("password", secretCipher.encrypt(incomingRawPass));
            }
        }
        else {
            String existingStoredPass = extractRawTargetPassword(existingOrNull.getConnectConfig());
            boolean existingHasPass = existingStoredPass != null && !existingStoredPass.isEmpty();
            if (!isNewPlainPassword(incomingRawPass)) {
                if (existingHasPass && hasTargetManagedFieldsChanged(existingOrNull, incoming)) {
                    throw new ApiException(400, MSG_MANAGED_FIELD_CHANGED);
                }
                if (existingHasPass) {
                    // Validate decryptability through the single entry point and pass encrypted copy forward.
                    String plain = decryptTargetPassword(existingOrNull, existingStoredPass);
                    incomingObj.put("password", secretCipher.encrypt(plain));
                }
                else {
                    incomingObj.put("password", "");
                }
            }
            else {
                incomingObj.put("password", secretCipher.encrypt(incomingRawPass));
            }
        }

        EtlTarget copy = new EtlTarget();
        copy.setId(incoming.getId());
        copy.setCode(incoming.getCode());
        copy.setName(incoming.getName());
        copy.setTargetType(incoming.getTargetType());
        copy.setWriterTemplateKey(incoming.getWriterTemplateKey());
        copy.setEnabled(incoming.getEnabled());
        copy.setIsDefault(incoming.getIsDefault());
        copy.setRemark(incoming.getRemark());
        copy.setConnectConfig(incomingJson == null || incomingJson.isBlank() ? incomingJson : writeJson(incomingObj));
        return copy;
    }

    public boolean isSourcePasswordChanged(EtlSource existing, String newPlainPassword)
    {
        if (existing == null || !hasStoredPassword(existing.getPass())) {
            return newPlainPassword != null && !newPlainPassword.isEmpty();
        }
        try {
            String existingPlain = decryptSourcePassword(existing);
            return !Objects.equals(existingPlain, newPlainPassword);
        }
        catch (SecretCryptoException ex) {
            // Allow an operator to overwrite a corrupted or key-mismatched password via the UI.
            return true;
        }
    }

    public boolean isTargetPasswordChanged(EtlTarget existing, String newPlainPassword)
    {
        if (existing == null || !hasStoredTargetPassword(existing.getConnectConfig())) {
            return newPlainPassword != null && !newPlainPassword.isEmpty();
        }
        try {
            String existingPlain = extractTargetPasswordPlain(existing);
            return !Objects.equals(existingPlain, newPlainPassword);
        }
        catch (SecretCryptoException ex) {
            // Allow recovery by overwriting an unreadable password.
            return true;
        }
    }

    /**
     * Detects whether any managed connection field changed on a source, ignoring non-managed fields
     * (name, schedule, remark, Mongo database/options, ES options) and ciphertext fields.
     */
    public boolean hasSourceManagedFieldsChanged(EtlSource existing, SourceRef incoming)
    {
        SourceRef existingRef = SourceRef.of(existing);
        String existingKind = resolveSourceKind(existingRef);
        String incomingKind = resolveSourceKind(incoming);
        if (!existingKind.equals(incomingKind)) {
            return true;
        }
        if (!Objects.equals(trimToEmpty(existingRef.username()), trimToEmpty(incoming.username()))) {
            return true;
        }
        return switch (existingKind) {
            case "MONGODB" -> !Objects.equals(extractMongoAddress(existingRef), extractMongoAddress(incoming))
                || !Objects.equals(extractMongoAuthDb(existingRef), extractMongoAuthDb(incoming));
            case "ELASTICSEARCH" -> !Objects.equals(extractEsEndpoints(existingRef), extractEsEndpoints(incoming));
            default -> !Objects.equals(trimToEmpty(existingRef.url()), trimToEmpty(incoming.url()));
        };
    }

    /**
     * Detects whether any managed connection field changed on a target.
     *
     * <p>Deliberately excludes {@code connect_config.password} so random AES-GCM IV differences
     * never produce a false positive. For HDFS targets, {@code hadoopConfig} is compared by full
     * key-value Map equality so no Hadoop/Kerberos routing key can slip past a partial whitelist.</p>
     */
    public boolean hasTargetManagedFieldsChanged(EtlTarget existing, EtlTarget incoming)
    {
        String existingKind = resolveTargetKind(existing);
        String incomingKind = resolveTargetKind(incoming);
        if (!existingKind.equals(incomingKind)) {
            return true;
        }
        ObjectNode existingNode = parseLenientObject(existing.getConnectConfig());
        ObjectNode incomingNode = parseLenientObject(incoming.getConnectConfig());

        if (!Objects.equals(trimToEmpty(textOrNull(existingNode.get("url"))),
            trimToEmpty(textOrNull(incomingNode.get("url"))))) {
            return true;
        }
        if (!Objects.equals(trimToEmpty(textOrNull(existingNode.get("username"))),
            trimToEmpty(textOrNull(incomingNode.get("username"))))) {
            return true;
        }

        if ("DORIS".equals(existingKind)) {
            return !Objects.equals(extractDorisLoadUrl(existingNode), extractDorisLoadUrl(incomingNode));
        }
        if ("HDFS".equals(existingKind)) {
            if (!Objects.equals(trimToEmpty(textOrNull(existingNode.get("defaultFS"))),
                trimToEmpty(textOrNull(incomingNode.get("defaultFS"))))) {
                return true;
            }
            boolean existingKrb = existingNode.path("enableKerberos").asBoolean(false);
            boolean incomingKrb = incomingNode.path("enableKerberos").asBoolean(false);
            if (existingKrb != incomingKrb) {
                return true;
            }
            Map<String, Object> existingHadoop = toCanonicalMap(existingNode.get("hadoopConfig"));
            Map<String, Object> incomingHadoop = toCanonicalMap(incomingNode.get("hadoopConfig"));
            return !Objects.equals(existingHadoop, incomingHadoop);
        }
        return false;
    }

    public static boolean isNewPlainPassword(String raw)
    {
        return raw != null && !raw.isEmpty() && !EtlSource.PASS_SENTINEL.equals(raw);
    }

    private String extractRawTargetPassword(String connectConfigJson)
    {
        if (connectConfigJson == null || connectConfigJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(connectConfigJson);
            if (node == null || !node.isObject()) {
                return null;
            }
            return textOrNull(node.get("password"));
        }
        catch (Exception ex) {
            return null;
        }
    }

    private ObjectNode parseConnectConfigObject(String json)
    {
        try {
            JsonNode parsed = objectMapper.readTree(json);
            if (!(parsed instanceof ObjectNode obj)) {
                throw new ApiException(400, "connectConfig 必须是 JSON 对象");
            }
            return obj;
        }
        catch (ApiException ex) {
            throw ex;
        }
        catch (Exception ex) {
            throw new ApiException(400, "Invalid connectConfig JSON");
        }
    }

    private ObjectNode parseLenientObject(String json)
    {
        if (json == null || json.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode parsed = objectMapper.readTree(json);
            return parsed instanceof ObjectNode obj ? obj : objectMapper.createObjectNode();
        }
        catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private String writeJson(ObjectNode node)
    {
        try {
            return objectMapper.writeValueAsString(node);
        }
        catch (Exception ex) {
            throw new ApiException(500, "Failed to serialize connectConfig JSON");
        }
    }

    private static String resolveSourceKind(SourceRef ref)
    {
        String explicit = trimToEmpty(ref.dbType()).toLowerCase(Locale.ROOT);
        String url = trimToEmpty(ref.url());
        if ("mongodb".equals(explicit) || "mongo".equals(explicit)) {
            return "MONGODB";
        }
        if ("elasticsearch".equals(explicit) || "es".equals(explicit)) {
            return "ELASTICSEARCH";
        }
        if (explicit.isEmpty() || "rdbms".equals(explicit)) {
            if (url.startsWith("mongodb://") || url.startsWith("mongodb+srv://")
                || (ref.connectConfig() != null && ref.connectConfig().has("address"))) {
                return "MONGODB";
            }
            if (url.startsWith("http://") || url.startsWith("https://")
                || (ref.connectConfig() != null && ref.connectConfig().has("endpoints"))) {
                return "ELASTICSEARCH";
            }
        }
        return "RDBMS";
    }

    private static List<String> extractMongoAddress(SourceRef ref)
    {
        JsonNode cfg = ref.connectConfig();
        if (cfg != null && cfg.has("address")) {
            List<String> list = new ArrayList<>();
            JsonNode addr = cfg.get("address");
            if (addr.isArray()) {
                addr.forEach(item -> {
                    if (item != null && !item.isNull()) {
                        String trimmed = item.asText().trim();
                        if (!trimmed.isEmpty()) {
                            list.add(trimmed);
                        }
                    }
                });
            }
            else if (addr.isTextual()) {
                for (String part : addr.asText().split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) {
                        list.add(trimmed);
                    }
                }
            }
            return list;
        }
        String url = trimToEmpty(ref.url());
        if (url.startsWith("mongodb://")) {
            try {
                return new ConnectionString(url).getHosts();
            }
            catch (Exception ignored) {
                // Fall back to raw URL so malformed edits still look changed.
            }
        }
        return List.of(url);
    }

    private static String extractMongoAuthDb(SourceRef ref)
    {
        JsonNode cfg = ref.connectConfig();
        if (cfg != null && cfg.isObject()) {
            String authDb = trimToEmpty(textOrNull(cfg.get("authDb")));
            if (!authDb.isEmpty()) {
                return authDb;
            }
            String database = trimToEmpty(textOrNull(cfg.get("database")));
            if (!database.isEmpty()) {
                return database;
            }
        }
        String url = trimToEmpty(ref.url());
        if (url.startsWith("mongodb://")) {
            try {
                ConnectionString cs = new ConnectionString(url);
                if (cs.getCredential() != null && cs.getCredential().getSource() != null) {
                    return cs.getCredential().getSource().trim();
                }
                return trimToEmpty(cs.getDatabase());
            }
            catch (Exception ignored) {
                return "";
            }
        }
        return "";
    }

    private static List<String> extractEsEndpoints(SourceRef ref)
    {
        List<String> raw = new ArrayList<>();
        JsonNode cfg = ref.connectConfig();
        if (cfg != null && cfg.has("endpoints")) {
            JsonNode node = cfg.get("endpoints");
            if (node.isArray()) {
                node.forEach(item -> {
                    if (item != null && !item.isNull()) {
                        raw.add(item.asText());
                    }
                });
            }
            else if (node.isTextual()) {
                for (String part : node.asText().split(",")) {
                    raw.add(part);
                }
            }
        }
        else {
            for (String part : trimToEmpty(ref.url()).split(",")) {
                raw.add(part);
            }
        }
        List<String> normalized = new ArrayList<>();
        for (String item : raw) {
            String trimmed = trimToEmpty(item);
            if (!trimmed.isEmpty()) {
                if (trimmed.endsWith("/")) {
                    trimmed = trimmed.substring(0, trimmed.length() - 1);
                }
                normalized.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        return normalized;
    }

    private static String resolveTargetKind(EtlTarget target)
    {
        String key = trimToEmpty(target.getWriterTemplateKey()).toUpperCase(Locale.ROOT);
        if ("WH".equals(key)) {
            return "HDFS";
        }
        if ("WD".equals(key)) {
            return "DORIS";
        }
        if ("WR".equals(key)) {
            return "RDBMS";
        }
        String type = trimToEmpty(target.getTargetType()).toUpperCase(Locale.ROOT);
        if (HDFS_TARGET_TYPES.contains(type)) {
            return "HDFS";
        }
        if (DORIS_TARGET_TYPES.contains(type)) {
            return "DORIS";
        }
        return "RDBMS";
    }

    private static List<String> extractDorisLoadUrl(ObjectNode node)
    {
        JsonNode loadUrl = node.get("loadUrl");
        if (loadUrl == null || loadUrl.isNull()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        if (loadUrl.isArray()) {
            loadUrl.forEach(item -> {
                if (item != null && item.isTextual()) {
                    String trimmed = item.asText().trim();
                    if (!trimmed.isEmpty()) {
                        result.add(trimmed);
                    }
                }
            });
        }
        else if (loadUrl.isTextual()) {
            for (String part : loadUrl.asText().split("[,;\\n]")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return result;
    }

    private static Map<String, Object> toCanonicalMap(JsonNode node)
    {
        Map<String, Object> map = new LinkedHashMap<>();
        if (node == null || node.isNull() || !node.isObject()) {
            return map;
        }
        node.properties().forEach(entry -> map.put(entry.getKey(), toCanonicalValue(entry.getValue())));
        return map;
    }

    private static Object toCanonicalValue(JsonNode value)
    {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isObject()) {
            return toCanonicalMap(value);
        }
        if (value.isArray()) {
            List<Object> items = new ArrayList<>();
            value.forEach(item -> items.add(toCanonicalValue(item)));
            return items;
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            return value.decimalValue().stripTrailingZeros();
        }
        return value.asText();
    }

    private static String textOrNull(JsonNode node)
    {
        return node == null || node.isNull() ? null : node.asText();
    }

    private static String trimToEmpty(String value)
    {
        return value == null ? "" : value.trim();
    }
}
