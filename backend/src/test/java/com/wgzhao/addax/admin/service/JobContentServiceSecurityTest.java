package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.TargetFamily;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.exception.IncrementalPositionUnavailableException;
import com.wgzhao.addax.admin.model.EtlJob;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.repository.EtlJobRepo;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import com.wgzhao.addax.admin.repository.VwEtlTableWithSourceRepo;
import com.wgzhao.addax.admin.security.CredentialCipherService;
import com.wgzhao.addax.admin.security.JobCredentialInjector;
import com.wgzhao.addax.admin.security.PluginConfigSecretValidator;
import com.wgzhao.addax.admin.security.PluginSecretConflictException;
import com.wgzhao.addax.admin.security.SecretCipher;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.source.SourceAdapter;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobContentServiceSecurityTest
{
    private static final String TEST_KEY = "t9K4mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT";
    private static final String MAIN_TEMPLATE = """
        {"job":{"content":{"reader":${reader},"writer":${writer}}}}
        """;

    private ObjectMapper objectMapper;
    private SecretCipher secretCipher;
    private CredentialCipherService credentialCipherService;
    private PluginConfigSecretValidator pluginConfigSecretValidator;
    private JobCredentialInjector jobCredentialInjector;

    private EtlJobRepo jobRepo;
    private VwEtlTableWithSourceRepo vwRepo;
    private EtlTargetRepo etlTargetRepo;
    private JobContentService jobContentService;

    @BeforeEach
    void setUp()
    {
        objectMapper = JsonMapper.builder().build();
        secretCipher = SecretCipher.fromRawKeys(TEST_KEY, null, null, null);
        credentialCipherService = new CredentialCipherService(secretCipher, objectMapper);
        pluginConfigSecretValidator = new PluginConfigSecretValidator();
        jobCredentialInjector = new JobCredentialInjector(objectMapper);

        jobRepo = mock(EtlJobRepo.class);
        EtlTableRepo tableRepo = mock(EtlTableRepo.class);
        ColumnService columnService = mock(ColumnService.class);
        ColumnMappingService columnMappingService = mock(ColumnMappingService.class);
        EtlJourService jourService = mock(EtlJourService.class);
        vwRepo = mock(VwEtlTableWithSourceRepo.class);
        SystemConfigService configService = mock(SystemConfigService.class);
        TargetAdapterRegistry targetAdapterRegistry = mock(TargetAdapterRegistry.class);
        StatService statService = mock(StatService.class);
        CalendarService calendarService = mock(CalendarService.class);
        SourceAdapterRegistry sourceAdapterRegistry = mock(SourceAdapterRegistry.class);
        CollectionScopeService collectionScopeService = mock(CollectionScopeService.class);
        etlTargetRepo = mock(EtlTargetRepo.class);

        when(columnMappingService.resolve(anyLong())).thenReturn(List.of());
        when(configService.getDateValues(any(), any())).thenReturn(Map.of("biz_date", "2026-12-18"));
        when(configService.getRdbms2RdbmsJobTemplate()).thenReturn(MAIN_TEMPLATE);

        LocalDate bizDate = LocalDate.of(2026, 12, 18);
        RunDateContext ctx = new RunDateContext(bizDate, bizDate, bizDate, bizDate);
        when(calendarService.contextForTable(any(), any(), any())).thenReturn(ctx);
        when(calendarService.contextForTable(any())).thenReturn(ctx);

        SourceAdapter sourceAdapter = mock(SourceAdapter.class);
        when(sourceAdapter.isIncrementalFilter(any())).thenReturn(false);
        when(sourceAdapter.buildReaderJob(any(), any())).thenAnswer(inv -> {
            ObjectNode reader = objectMapper.createObjectNode();
            reader.put("name", "mysqlreader");
            ObjectNode param = reader.putObject("parameter");
            param.put("username", "src_user");
            param.put("password", JobCredentialInjector.SOURCE_PASSWORD_PLACEHOLDER);
            return reader;
        });
        doAnswer(inv -> {
            ObjectNode param = inv.getArgument(0);
            JsonNode custom = inv.getArgument(1);
            if (custom != null && custom.isObject()) {
                custom.properties().forEach(e -> param.set(e.getKey(), e.getValue()));
            }
            return null;
        }).when(sourceAdapter).mergeReaderPluginConfig(any(), any(), any(), any());
        when(sourceAdapterRegistry.resolve(any(VwEtlTableWithSource.class))).thenReturn(sourceAdapter);

        TargetAdapter targetAdapter = mock(TargetAdapter.class);
        when(targetAdapter.getFamily()).thenReturn(TargetFamily.RDBMS);
        when(targetAdapter.buildWriterJobForDate(any(), any(RunDateContext.class), any(LocalDateTime.class)))
            .thenReturn("""
                {"name":"postgresqlwriter","parameter":{"username":"dst_user","password":"${__ADDAX_TARGET_PASSWORD__}"}}
                """);
        when(targetAdapterRegistry.resolve(any())).thenReturn(targetAdapter);

        when(jobRepo.findById(anyLong())).thenReturn(Optional.empty());
        when(jobRepo.save(any(EtlJob.class))).thenAnswer(inv -> inv.getArgument(0));

        jobContentService = new JobContentService(
            jobRepo,
            tableRepo,
            columnService,
            columnMappingService,
            jourService,
            vwRepo,
            configService,
            targetAdapterRegistry,
            statService,
            objectMapper,
            calendarService,
            sourceAdapterRegistry,
            collectionScopeService,
            etlTargetRepo,
            credentialCipherService,
            pluginConfigSecretValidator,
            jobCredentialInjector
        );
    }

    @Test
    void lazyDecryptSkipsDecryptionWhenPluginConfigsHaveNoSensitiveKeys() throws Exception
    {
        VwEtlTableWithSource table = baseTable(10L);
        // Deliberately corrupted ciphertext on both source and target: must NOT be decrypted when plugin configs are clean.
        table.setPass("enc:v2:deadbeef:corrupted:source");
        table.setReaderPluginConfig(objectMapper.readTree("{\"fetchSize\":500}"));
        table.setWriterPluginConfig(objectMapper.readTree("{\"batchSize\":1000}"));
        when(vwRepo.findById(10L)).thenReturn(Optional.of(table));

        EtlTarget target = new EtlTarget();
        target.setId(5L);
        target.setTargetType("POSTGRESQL");
        target.setConnectConfig("{\"url\":\"jdbc:postgresql://pg:5432/ods\",\"password\":\"enc:v2:deadbeef:corrupted:target\"}");
        when(etlTargetRepo.findById(5L)).thenReturn(Optional.of(target));

        String rendered = jobContentService.resolveOrRenderPlaceholderTemplate(10L);
        JsonNode root = objectMapper.readTree(rendered);
        assertEquals(JobCredentialInjector.SOURCE_PASSWORD_PLACEHOLDER,
            root.at("/job/content/reader/parameter/password").asText());
        assertEquals(JobCredentialInjector.TARGET_PASSWORD_PLACEHOLDER,
            root.at("/job/content/writer/parameter/password").asText());
        assertEquals(500, root.at("/job/content/reader/parameter/fetchSize").asInt());
        assertEquals(1000, root.at("/job/content/writer/parameter/batchSize").asInt());
        verify(etlTargetRepo, never()).findById(anyLong());
    }

    @Test
    void ignoresLegacySensitiveKeyMatchingEffectivePasswordAndOutputsPlaceholderTemplate() throws Exception
    {
        VwEtlTableWithSource table = baseTable(11L);
        table.setPass(secretCipher.encrypt("MatchSrc!1"));
        table.setReaderPluginConfig(objectMapper.readTree("{\"fetchSize\":256,\"password\":\"MatchSrc!1\"}"));
        table.setWriterPluginConfig(objectMapper.readTree("{\"batchSize\":512,\"password\":\"MatchTgt!2\"}"));
        when(vwRepo.findById(11L)).thenReturn(Optional.of(table));

        EtlTarget target = new EtlTarget();
        target.setId(5L);
        target.setTargetType("POSTGRESQL");
        target.setConnectConfig("{\"url\":\"jdbc:postgresql://pg:5432/ods\",\"password\":\""
            + secretCipher.encrypt("MatchTgt!2") + "\"}");
        when(etlTargetRepo.findById(5L)).thenReturn(Optional.of(target));

        String rendered = jobContentService.resolveOrRenderPlaceholderTemplate(11L);
        assertFalse(rendered.contains("MatchSrc!1"));
        assertFalse(rendered.contains("MatchTgt!2"));
        JsonNode root = objectMapper.readTree(rendered);
        assertEquals(JobCredentialInjector.SOURCE_PASSWORD_PLACEHOLDER,
            root.at("/job/content/reader/parameter/password").asText());
        assertEquals(JobCredentialInjector.TARGET_PASSWORD_PLACEHOLDER,
            root.at("/job/content/writer/parameter/password").asText());
        assertEquals(256, root.at("/job/content/reader/parameter/fetchSize").asInt());
        assertEquals(512, root.at("/job/content/writer/parameter/batchSize").asInt());
        assertTrue(jobCredentialInjector.validateCachedTemplate(rendered).valid());
    }

    @Test
    void rejectsMismatchedLegacySensitiveKeyWithoutSavingOrFallingBackToStaleCache() throws Exception
    {
        VwEtlTableWithSource table = baseTable(12L);
        table.setPass(secretCipher.encrypt("RealSrcPass!1"));
        table.setReaderPluginConfig(objectMapper.readTree("{\"password\":\"StaleOtherPass!9\"}"));
        when(vwRepo.findById(12L)).thenReturn(Optional.of(table));

        // Seed a stale cached EtlJob with legacy plaintext so resolveOrRenderPlaceholderTemplate must reject it and re-render.
        EtlJob staleJob = new EtlJob();
        staleJob.setTid(12L);
        staleJob.setGeneratedForDate(LocalDate.of(2026, 12, 18));
        staleJob.setGeneratedCalendar("nature");
        staleJob.setJob("{\"job\":{\"content\":{\"reader\":{\"parameter\":{\"password\":\"old-plain\"}},\"writer\":{\"parameter\":{}}}}}");
        when(jobRepo.findById(12L)).thenReturn(Optional.of(staleJob));

        PluginSecretConflictException ex = assertThrows(
            PluginSecretConflictException.class,
            () -> jobContentService.resolveOrRenderPlaceholderTemplate(12L));

        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("reader_plugin_config.password"));
        assertTrue(ex.getMessage().contains("src_db.orders -> ods_db.ods_orders"));
        assertFalse(ex.getMessage().contains("StaleOtherPass!9"));
        assertFalse(ex.getMessage().contains("RealSrcPass!1"));
        verify(jobRepo, never()).save(any(EtlJob.class));
    }

    @Test
    void resolveOrRenderPlaceholderTemplateReturnsChineseActionableErrorsForAllFailurePaths()
    {
        // 1. Missing table -> 404 Chinese message.
        when(vwRepo.findById(404L)).thenReturn(Optional.empty());
        ApiException missingEx = assertThrows(
            ApiException.class, () -> jobContentService.resolveOrRenderPlaceholderTemplate(404L));
        assertEquals(404, missingEx.getCode());
        assertEquals("采集表不存在", missingEx.getMessage());

        // 2. IncrementalPositionUnavailableException -> uniform Chinese 400 message without leaking raw exception text.
        VwEtlTableWithSource incBroken = baseTable(400L);
        incBroken.setWriterPluginConfig(objectMapper.createObjectNode().put("password", "trigger-lookup"));
        when(vwRepo.findById(400L)).thenReturn(Optional.of(incBroken));
        when(jobRepo.findById(400L)).thenReturn(Optional.empty());
        doThrow(new IncrementalPositionUnavailableException("raw English incremental error", null))
            .when(etlTargetRepo).findById(anyLong());

        ApiException incEx = assertThrows(
            ApiException.class, () -> jobContentService.resolveOrRenderPlaceholderTemplate(400L));
        assertEquals(400, incEx.getCode());
        assertEquals("目标端增量位点不可用，请检查目标端连接或按业务日期补采", incEx.getMessage());
        assertFalse(incEx.getMessage().contains("raw English"));

        // 3. Pure English technical RuntimeException -> Chinese fallback, never exposing raw English text.
        VwEtlTableWithSource broken = baseTable(500L);
        broken.setWriterPluginConfig(objectMapper.createObjectNode().put("password", "trigger-lookup"));
        when(vwRepo.findById(500L)).thenReturn(Optional.of(broken));
        when(jobRepo.findById(500L)).thenReturn(Optional.empty());
        doThrow(new IllegalStateException("raw technical NPE detail"))
            .when(etlTargetRepo).findById(anyLong());

        ApiException renderEx = assertThrows(
            ApiException.class, () -> jobContentService.resolveOrRenderPlaceholderTemplate(500L));
        assertEquals(500, renderEx.getCode());
        assertEquals("生成采集任务模板失败：请检查采集源、目标端连接及作业模板配置后重试", renderEx.getMessage());
        assertFalse(renderEx.getMessage().contains("raw technical NPE detail"));

        // 4. Chinese RuntimeException summary is preserved with Chinese prefix.
        VwEtlTableWithSource cnBroken = baseTable(501L);
        cnBroken.setWriterPluginConfig(objectMapper.createObjectNode().put("password", "trigger-lookup"));
        when(vwRepo.findById(501L)).thenReturn(Optional.of(cnBroken));
        when(jobRepo.findById(501L)).thenReturn(Optional.empty());
        doThrow(new IllegalStateException("目标端未配置有效写入模板"))
            .when(etlTargetRepo).findById(anyLong());

        ApiException cnEx = assertThrows(
            ApiException.class, () -> jobContentService.resolveOrRenderPlaceholderTemplate(501L));
        assertEquals(500, cnEx.getCode());
        assertEquals("生成采集任务模板失败：目标端未配置有效写入模板", cnEx.getMessage());
    }

    private static VwEtlTableWithSource baseTable(long tid)
    {
        VwEtlTableWithSource table = new VwEtlTableWithSource();
        table.setId(tid);
        table.setSid(1);
        table.setSourceDb("src_db");
        table.setSourceTable("orders");
        table.setTargetId(5L);
        table.setTargetDb("ods_db");
        table.setTargetTable("ods_orders");
        table.setCalendar("nature");
        return table;
    }
}
