package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.dto.EtlTargetView;
import com.wgzhao.addax.admin.dto.SourceView;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import com.wgzhao.addax.admin.service.EtlTargetService;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.source.SourceRef;
import com.wgzhao.addax.admin.service.source.es.EsConnectConfig;
import com.wgzhao.addax.admin.service.source.mongo.MongoConnectConfig;
import com.wgzhao.addax.admin.service.target.RdbmsWriterPlugins;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CredentialCipherAndContractTest
{
    private static final String KEY_1 = "t9K4mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT";

    private ObjectMapper objectMapper;
    private SecretCipher secretCipher;
    private CredentialCipherService service;

    @BeforeEach
    void setUp()
    {
        objectMapper = JsonMapper.builder().build();
        secretCipher = SecretCipher.fromRawKeys(KEY_1, null, null, null);
        service = new CredentialCipherService(secretCipher, objectMapper);
    }

    @Test
    void sourceViewOmitsPasswordAndSentinelAndTrimsHasStoredPasswordByRole() throws Exception
    {
        EtlSource source = new EtlSource();
        source.setId(10);
        source.setName("CoreDB");
        source.setUrl("jdbc:mysql://db.internal:3306/core");
        source.setUsername("reader");
        source.setPass(secretCipher.encrypt("TopSecret!1"));

        SourceView operatorView = SourceView.of(source, true);
        String operatorJson = objectMapper.writeValueAsString(operatorView);
        JsonNode operatorTree = objectMapper.readTree(operatorJson);
        assertFalse(operatorTree.has("pass"));
        assertFalse(operatorJson.contains(EtlSource.PASS_SENTINEL));
        assertFalse(operatorJson.contains("TopSecret!1"));
        assertFalse(operatorJson.contains("enc:v2:"));
        assertTrue(operatorTree.get("hasStoredPassword").asBoolean());

        SourceView viewerView = SourceView.of(source, false);
        String viewerJson = objectMapper.writeValueAsString(viewerView);
        JsonNode viewerTree = objectMapper.readTree(viewerJson);
        assertFalse(viewerTree.has("pass"));
        assertFalse(viewerTree.has("hasStoredPassword"), "Non-operational callers must omit hasStoredPassword");
        assertNull(viewerView.getHasStoredPassword());
    }

    @Test
    void targetViewOmitsPasswordForAdminAndOmitsHasStoredPasswordForNonAdmin() throws Exception
    {
        EtlTargetService targetService = new EtlTargetService(
            mock(EtlTargetRepo.class),
            mock(EtlTableRepo.class),
            mock(TargetAdapterRegistry.class),
            mock(RdbmsWriterPlugins.class),
            objectMapper,
            mock(CollectionScopeService.class),
            service
        );

        EtlTarget target = new EtlTarget();
        target.setId(3L);
        target.setCode("ODS_PG");
        target.setName("ODS PG");
        target.setTargetType("POSTGRESQL");
        target.setWriterTemplateKey("wR");
        target.setConnectConfig("{\"url\":\"jdbc:postgresql://pg:5432/ods\",\"username\":\"etl\",\"password\":\""
            + secretCipher.encrypt("PgSecret!9") + "\"}");

        EtlTargetView adminView = targetService.toView(target, true);
        String adminJson = objectMapper.writeValueAsString(adminView);
        assertFalse(adminJson.contains("PgSecret!9"));
        assertFalse(adminJson.contains("enc:v2:"));
        assertFalse(adminJson.contains(EtlSource.PASS_SENTINEL));
        JsonNode adminCfg = objectMapper.readTree(adminView.connectConfig());
        assertFalse(adminCfg.has("password"));
        assertEquals("etl", adminCfg.get("username").asText());
        assertEquals(Boolean.TRUE, adminView.hasStoredPassword());

        EtlTargetView nonAdminView = targetService.toView(target, false);
        String nonAdminJson = objectMapper.writeValueAsString(nonAdminView);
        JsonNode nonAdminTree = objectMapper.readTree(nonAdminJson);
        assertFalse(nonAdminTree.has("hasStoredPassword"), "Non-admin target view must omit hasStoredPassword");
        assertNull(nonAdminView.hasStoredPassword());
    }

    @Test
    void rejectsSentinelOnCreateAndEnforcesManagedFieldsGuardForSources() throws Exception
    {
        ApiException createWithSentinel = assertThrows(
            ApiException.class, () -> service.resolvePasswordForSourceCreate(EtlSource.PASS_SENTINEL));
        assertEquals(400, createWithSentinel.getCode());
        assertTrue(createWithSentinel.getMessage().contains("新建时必须填写密码"));

        // RDBMS source: changing url/username with stored password and blank/sentinel pass -> 400
        EtlSource existingRdbms = new EtlSource();
        existingRdbms.setId(1);
        existingRdbms.setDbType("mysql");
        existingRdbms.setUrl("jdbc:mysql://db1:3306/app");
        existingRdbms.setUsername("etl");
        existingRdbms.setPass(secretCipher.encrypt("OldPass!1"));

        EtlSource renamedOnly = new EtlSource();
        renamedOnly.setId(1);
        renamedOnly.setDbType("mysql");
        renamedOnly.setUrl("jdbc:mysql://db1:3306/app");
        renamedOnly.setUsername("etl");
        renamedOnly.setPass(""); // blank retains stored ciphertext
        var kept = service.resolvePasswordForSourceUpdate(existingRdbms, renamedOnly);
        assertEquals(existingRdbms.getPass(), kept.persistedValue());
        assertFalse(kept.passwordChanged());

        EtlSource hostChanged = new EtlSource();
        hostChanged.setId(1);
        hostChanged.setDbType("mysql");
        hostChanged.setUrl("jdbc:mysql://attacker:3306/app");
        hostChanged.setUsername("etl");
        hostChanged.setPass(EtlSource.PASS_SENTINEL);
        ApiException blocked = assertThrows(
            ApiException.class, () -> service.resolvePasswordForSourceUpdate(existingRdbms, hostChanged));
        assertEquals(400, blocked.getCode());

        // Test-connect also blocks host swap with sentinel or blank password
        SourceRef attackerRef = new SourceRef(1, "mysql", "jdbc:mysql://attacker:3306/app",
            "etl", EtlSource.PASS_SENTINEL, null);
        assertEquals(400, assertThrows(
            ApiException.class, () -> service.resolvePasswordForSourceTestConnect(existingRdbms, attackerRef)).getCode());

        // Providing a new non-empty password unblocks both update and test-connect
        hostChanged.setPass("NewPass!2");
        var updated = service.resolvePasswordForSourceUpdate(existingRdbms, hostChanged);
        assertTrue(updated.passwordChanged());
        assertTrue(updated.persistedValue().startsWith("enc:v2:"));
        assertEquals("NewPass!2", secretCipher.decrypt(updated.persistedValue(), null));

        // MongoDB: changing non-managed database/options does NOT trigger 400, but address/authDb DOES
        EtlSource mongo = new EtlSource();
        mongo.setId(2);
        mongo.setDbType("mongodb");
        mongo.setUrl("mongodb://m1:27017/db1");
        mongo.setUsername("muser");
        mongo.setPass(secretCipher.encrypt("MongoPass!1"));
        mongo.setConnectConfig(objectMapper.readTree(
            "{\"address\":[\"m1:27017\"],\"database\":\"db1\",\"authDb\":\"admin\",\"options\":{\"tls\":\"false\"}}"));

        SourceRef mongoDbOnlyChanged = new SourceRef(2, "mongodb", "mongodb://m1:27017/db2", "muser", "",
            objectMapper.readTree("{\"address\":[\"m1:27017\"],\"database\":\"db2\",\"authDb\":\"admin\",\"options\":{\"tls\":\"true\"}}"));
        assertFalse(service.hasSourceManagedFieldsChanged(mongo, mongoDbOnlyChanged));

        SourceRef mongoAuthDbChanged = new SourceRef(2, "mongodb", "mongodb://m1:27017/db1", "muser", "",
            objectMapper.readTree("{\"address\":[\"m1:27017\"],\"database\":\"db1\",\"authDb\":\"other\",\"options\":{}}"));
        assertTrue(service.hasSourceManagedFieldsChanged(mongo, mongoAuthDbChanged));

        // ES: changing options does NOT trigger 400, changing endpoints DOES
        EtlSource es = new EtlSource();
        es.setId(3);
        es.setDbType("elasticsearch");
        es.setUrl("http://es1:9200");
        es.setUsername("elastic");
        es.setPass(secretCipher.encrypt("EsPass!1"));
        es.setConnectConfig(objectMapper.readTree("{\"endpoints\":[\"http://es1:9200\"],\"options\":{\"scroll\":\"5m\"}}"));

        SourceRef esOptionChanged = new SourceRef(3, "elasticsearch", "http://es1:9200", "elastic", "",
            objectMapper.readTree("{\"endpoints\":[\"http://es1:9200/\"],\"options\":{\"scroll\":\"10m\"}}"));
        assertFalse(service.hasSourceManagedFieldsChanged(es, esOptionChanged));

        SourceRef esEndpointChanged = new SourceRef(3, "elasticsearch", "http://es2:9200", "elastic", "",
            objectMapper.readTree("{\"endpoints\":[\"http://es2:9200\"],\"options\":{\"scroll\":\"5m\"}}"));
        assertTrue(service.hasSourceManagedFieldsChanged(es, esEndpointChanged));
    }

    @Test
    void enforcesHdfsHadoopConfigFullMapEqualityAndIgnoresRandomIvCiphertextDifference()
    {
        String ct1 = secretCipher.encrypt("HivePass!1");
        String ct2 = secretCipher.encrypt("HivePass!1");
        assertNotEquals(ct1, ct2);

        EtlTarget existingHdfs = new EtlTarget();
        existingHdfs.setId(9L);
        existingHdfs.setTargetType("HDFS");
        existingHdfs.setWriterTemplateKey("wH");
        existingHdfs.setConnectConfig("""
            {
              "url": "jdbc:hive2://hs2:10000/default",
              "username": "hive",
              "password": "%s",
              "defaultFS": "hdfs://ns1",
              "enableKerberos": true,
              "storageFormat": "orc",
              "hdfsPrefix": "/ods",
              "hadoopConfig": {
                "fs.defaultFS": "hdfs://ns1",
                "dfs.namenode.rpc-address.ns1.nn1": "nn1:8020"
              }
            }
            """.formatted(ct1));

        // Different key order in hadoopConfig + different ciphertext IV + non-managed fields changed -> NOT changed
        EtlTarget sameManaged = new EtlTarget();
        sameManaged.setId(9L);
        sameManaged.setTargetType("HDFS");
        sameManaged.setWriterTemplateKey("wH");
        sameManaged.setConnectConfig("""
            {
              "url": "jdbc:hive2://hs2:10000/default",
              "username": "hive",
              "password": "%s",
              "defaultFS": "hdfs://ns1",
              "enableKerberos": true,
              "storageFormat": "parquet",
              "hdfsPrefix": "/ods_v2",
              "hadoopConfig": {
                "dfs.namenode.rpc-address.ns1.nn1": "nn1:8020",
                "fs.defaultFS": "hdfs://ns1"
              }
            }
            """.formatted(ct2));
        assertFalse(service.hasTargetManagedFieldsChanged(existingHdfs, sameManaged));

        // Leaving password blank when managed fields didn't change retains original ciphertext
        EtlTarget blankPassSameManaged = new EtlTarget();
        blankPassSameManaged.setId(9L);
        blankPassSameManaged.setTargetType("HDFS");
        blankPassSameManaged.setWriterTemplateKey("wH");
        blankPassSameManaged.setConnectConfig("""
            {
              "url": "jdbc:hive2://hs2:10000/default",
              "username": "hive",
              "password": "",
              "defaultFS": "hdfs://ns1",
              "enableKerberos": true,
              "storageFormat": "parquet",
              "hadoopConfig": {
                "dfs.namenode.rpc-address.ns1.nn1": "nn1:8020",
                "fs.defaultFS": "hdfs://ns1"
              }
            }
            """);
        var updateRes = service.prepareTargetConnectConfigForUpdate(existingHdfs, blankPassSameManaged);
        assertFalse(updateRes.passwordChanged());
        assertTrue(updateRes.persistedConnectConfig().contains(ct1));

        // Changing ANY key in hadoopConfig (such as dfs.namenode.rpc-address) -> blocked with 400!
        EtlTarget changedRpc = new EtlTarget();
        changedRpc.setId(9L);
        changedRpc.setTargetType("HDFS");
        changedRpc.setWriterTemplateKey("wH");
        changedRpc.setConnectConfig("""
            {
              "url": "jdbc:hive2://hs2:10000/default",
              "username": "hive",
              "password": "",
              "defaultFS": "hdfs://ns1",
              "enableKerberos": true,
              "hadoopConfig": {
                "fs.defaultFS": "hdfs://ns1",
                "dfs.namenode.rpc-address.ns1.nn1": "evil-nn:8020"
              }
            }
            """);
        assertTrue(service.hasTargetManagedFieldsChanged(existingHdfs, changedRpc));
        assertEquals(400, assertThrows(
            ApiException.class, () -> service.prepareTargetConnectConfigForUpdate(existingHdfs, changedRpc)).getCode());
        assertEquals(400, assertThrows(
            ApiException.class, () -> service.resolveTargetForFormCheck(existingHdfs, changedRpc)).getCode());

        // Passwordless HDFS target changing url/defaultFS does NOT trigger 400
        EtlTarget passwordless = new EtlTarget();
        passwordless.setId(10L);
        passwordless.setTargetType("HDFS");
        passwordless.setWriterTemplateKey("wH");
        passwordless.setConnectConfig("{\"url\":\"jdbc:hive2://hs2:10000\",\"username\":\"\",\"password\":\"\",\"defaultFS\":\"hdfs://ns1\"}");
        EtlTarget passwordlessEdited = new EtlTarget();
        passwordlessEdited.setId(10L);
        passwordlessEdited.setTargetType("HDFS");
        passwordlessEdited.setWriterTemplateKey("wH");
        passwordlessEdited.setConnectConfig("{\"url\":\"jdbc:hive2://hs2-new:10000\",\"username\":\"\",\"password\":\"\",\"defaultFS\":\"hdfs://ns2\"}");
        var resNoPass = service.prepareTargetConnectConfigForUpdate(passwordless, passwordlessEdited);
        assertFalse(resNoPass.passwordChanged());
    }

    @Test
    void enforcesDorisLoadUrlGuardAndSemanticPasswordChangedFlag()
    {
        EtlTarget doris = new EtlTarget();
        doris.setId(15L);
        doris.setTargetType("DORIS");
        doris.setWriterTemplateKey("wD");
        doris.setConnectConfig("{\"url\":\"jdbc:mysql://fe1:9030/ods\",\"username\":\"root\",\"password\":\""
            + secretCipher.encrypt("Doris!123") + "\",\"loadUrl\":[\"fe1:8030\"],\"batchSize\":2048}");

        // Changing batchSize only does not trigger 400
        EtlTarget batchChanged = new EtlTarget();
        batchChanged.setId(15L);
        batchChanged.setTargetType("DORIS");
        batchChanged.setWriterTemplateKey("wD");
        batchChanged.setConnectConfig(
            "{\"url\":\"jdbc:mysql://fe1:9030/ods\",\"username\":\"root\",\"password\":\"\",\"loadUrl\":[\"fe1:8030\"],\"batchSize\":4096}");
        assertFalse(service.hasTargetManagedFieldsChanged(doris, batchChanged));

        // Changing loadUrl triggers 400 if password omitted
        EtlTarget loadUrlChanged = new EtlTarget();
        loadUrlChanged.setId(15L);
        loadUrlChanged.setTargetType("DORIS");
        loadUrlChanged.setWriterTemplateKey("wD");
        loadUrlChanged.setConnectConfig(
            "{\"url\":\"jdbc:mysql://fe1:9030/ods\",\"username\":\"root\",\"password\":\"\",\"loadUrl\":[\"evil:8030\"],\"batchSize\":2048}");
        assertTrue(service.hasTargetManagedFieldsChanged(doris, loadUrlChanged));
        assertEquals(400, assertThrows(
            ApiException.class, () -> service.resolveTargetForFormCheck(doris, loadUrlChanged)).getCode());

        // Re-submitting the exact same plain password re-encrypts with new IV but reports passwordChanged=false
        EtlTarget samePlainPass = new EtlTarget();
        samePlainPass.setId(15L);
        samePlainPass.setTargetType("DORIS");
        samePlainPass.setWriterTemplateKey("wD");
        samePlainPass.setConnectConfig(
            "{\"url\":\"jdbc:mysql://fe1:9030/ods\",\"username\":\"root\",\"password\":\"Doris!123\",\"loadUrl\":[\"fe1:8030\"]}");
        var outcome = service.prepareTargetConnectConfigForUpdate(doris, samePlainPass);
        assertFalse(outcome.passwordChanged());
        assertTrue(outcome.persistedConnectConfig().contains("enc:v2:"));
    }

    @Test
    void etlSourceEntitySerializationOmitsPassFieldAndSecrets() throws Exception
    {
        EtlSource encryptedSource = new EtlSource();
        encryptedSource.setId(42);
        encryptedSource.setName("Core MySQL");
        encryptedSource.setUrl("jdbc:mysql://db:3306/core");
        encryptedSource.setUsername("reader");
        encryptedSource.setPass(secretCipher.encrypt("TopSecretCipher!9"));

        String encryptedJson = objectMapper.writeValueAsString(encryptedSource);
        JsonNode encryptedTree = objectMapper.readTree(encryptedJson);
        assertFalse(encryptedTree.has("pass"), "EtlSource JSON must never serialize the pass property");
        assertFalse(encryptedJson.contains("TopSecretCipher!9"));
        assertFalse(encryptedJson.contains("enc:v2:"));
        assertFalse(encryptedJson.contains(EtlSource.PASS_SENTINEL));

        EtlSource plaintextSource = new EtlSource();
        plaintextSource.setId(43);
        plaintextSource.setName("Legacy Plain");
        plaintextSource.setPass("LegacyPlainPass!1");

        String plainJson = objectMapper.writeValueAsString(plaintextSource);
        assertFalse(objectMapper.readTree(plainJson).has("pass"));
        assertFalse(plainJson.contains("LegacyPlainPass!1"));

        // Deserialization (WRITE_ONLY) must continue binding incoming request passwords.
        EtlSource deserialized = objectMapper.readValue(
            "{\"name\":\"Src 1\",\"pass\":\"IncomingPass!2\"}", EtlSource.class);
        assertEquals("IncomingPass!2", deserialized.getPass());
    }

    @Test
    void allowsEmptyPasswordOnCreateForAllTypesRejectsSentinelAndPreservesMongoEsAuthPair()
    {
        // RDBMS source create: null/empty password is valid (e.g. trust-auth PG / local dev); sentinel -> 400
        EtlSource trustPg = new EtlSource();
        trustPg.setDbType("postgresql");
        trustPg.setUrl("jdbc:postgresql://pg:5432/app");
        trustPg.setUsername("etl");
        trustPg.setPass("");
        assertEquals("", service.resolvePasswordForSourceCreate(trustPg));

        trustPg.setPass(null);
        assertNull(service.resolvePasswordForSourceCreate(trustPg));
        assertEquals(Boolean.FALSE, SourceView.of(trustPg, true).getHasStoredPassword());

        trustPg.setPass(EtlSource.PASS_SENTINEL);
        ApiException sourceSentinelEx = assertThrows(
            ApiException.class, () -> service.resolvePasswordForSourceCreate(trustPg));
        assertEquals(400, sourceSentinelEx.getCode());
        assertTrue(sourceSentinelEx.getMessage().contains("新建时必须填写密码"));

        // RDBMS target create via EtlTargetService: empty password succeeds and reports hasStoredPassword=false
        EtlTargetRepo targetRepo = mock(EtlTargetRepo.class);
        TargetAdapterRegistry adapterRegistry = mock(TargetAdapterRegistry.class);
        TargetAdapter rdbmsAdapter = mock(TargetAdapter.class);
        when(targetRepo.findByCode(any())).thenReturn(Optional.empty());
        when(targetRepo.save(any(EtlTarget.class))).thenAnswer(inv -> {
            EtlTarget t = inv.getArgument(0);
            t.setId(77L);
            return t;
        });
        when(adapterRegistry.resolveForTarget(any(EtlTarget.class))).thenReturn(rdbmsAdapter);

        EtlTargetService targetService = new EtlTargetService(
            targetRepo,
            mock(EtlTableRepo.class),
            adapterRegistry,
            mock(RdbmsWriterPlugins.class),
            objectMapper,
            mock(CollectionScopeService.class),
            service
        );

        EtlTarget passwordlessRdbmsTarget = new EtlTarget();
        passwordlessRdbmsTarget.setCode("ODS_PG_TRUST");
        passwordlessRdbmsTarget.setName("ODS PG Trust");
        passwordlessRdbmsTarget.setTargetType("POSTGRESQL");
        passwordlessRdbmsTarget.setWriterTemplateKey("wR");
        passwordlessRdbmsTarget.setConnectConfig("{\"url\":\"jdbc:postgresql://pg:5432/ods\",\"username\":\"etl\",\"password\":\"\"}");

        EtlTarget created = targetService.create(passwordlessRdbmsTarget);
        EtlTargetView adminView = targetService.toView(created, true);
        assertEquals(Boolean.FALSE, adminView.hasStoredPassword(),
            "Passwordless RDBMS target must succeed on create with hasStoredPassword=false");

        // RDBMS target create with sentinel still returns 400
        EtlTarget sentinelTarget = new EtlTarget();
        sentinelTarget.setCode("ODS_PG_SENTINEL");
        sentinelTarget.setName("ODS PG Sentinel");
        sentinelTarget.setTargetType("POSTGRESQL");
        sentinelTarget.setWriterTemplateKey("wR");
        sentinelTarget.setConnectConfig("{\"url\":\"jdbc:postgresql://pg:5432/ods\",\"username\":\"etl\",\"password\":\""
            + EtlSource.PASS_SENTINEL + "\"}");
        ApiException targetSentinelEx = assertThrows(
            ApiException.class, () -> targetService.create(sentinelTarget));
        assertEquals(400, targetSentinelEx.getCode());
        assertTrue(targetSentinelEx.getMessage().contains("新建时必须填写密码"));

        // MongoDB / Elasticsearch engine auth-pair validation remains intact
        MongoConnectConfig mongoCfg = new MongoConnectConfig(List.of("mongo:27017"), "app", "admin", Map.of());
        assertDoesNotThrow(() -> mongoCfg.validate("", ""));
        assertDoesNotThrow(() -> mongoCfg.validate("muser", "mpass"));
        ApiException mongoUserOnly = assertThrows(ApiException.class, () -> mongoCfg.validate("muser", ""));
        assertEquals(400, mongoUserOnly.getCode());
        assertTrue(mongoUserOnly.getMessage().contains("必须同时填写或同时留空"));
        ApiException mongoPassOnly = assertThrows(ApiException.class, () -> mongoCfg.validate("", "mpass"));
        assertEquals(400, mongoPassOnly.getCode());

        EsConnectConfig esCfg = new EsConnectConfig(List.of("http://es:9200"), Map.of());
        assertDoesNotThrow(() -> esCfg.validate("", ""));
        assertDoesNotThrow(() -> esCfg.validate("elastic", "espass"));
        ApiException esUserOnly = assertThrows(ApiException.class, () -> esCfg.validate("elastic", ""));
        assertEquals(400, esUserOnly.getCode());
        assertTrue(esUserOnly.getMessage().contains("必须同时填写或同时留空"));
        ApiException esPassOnly = assertThrows(ApiException.class, () -> esCfg.validate("", "espass"));
        assertEquals(400, esPassOnly.getCode());
    }
}
