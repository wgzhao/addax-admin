package com.wgzhao.addax.admin.service;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.wgzhao.addax.admin.dto.CollectionSchemaPreviewRequest;
import com.wgzhao.addax.admin.dto.TargetTableMetadata;
import com.wgzhao.addax.admin.model.EtlColumn;
import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.repository.EtlSourceRepo;
import com.wgzhao.addax.admin.security.CredentialCipherService;
import com.wgzhao.addax.admin.security.SecretCipher;
import com.wgzhao.addax.admin.service.source.SchemaMode;
import com.wgzhao.addax.admin.service.source.SourceAdapter;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.source.SourceField;
import com.wgzhao.addax.admin.service.source.SourceSchema;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TargetContractServiceTest
{
    @Test
    void partitionColumnLeakedIntoColumnsIsNotReportedAsUnmapped() throws Exception
    {
        TargetAdapterRegistry registry = mock(TargetAdapterRegistry.class);
        TargetAdapter adapter = mock(TargetAdapter.class);
        ColumnMappingService mappings = mock(ColumnMappingService.class);
        TargetContractService service = new TargetContractService(registry, mappings);

        VwEtlTableWithSource table = new VwEtlTableWithSource();
        table.setId(54L);
        table.setTargetDb("odsmd");
        table.setTargetTable("order_statistic");
        table.setTargetOptions(JsonMapper.builder().build().readTree("""
            {"hdfs":{"partitionBindings":[
              {"name":"logdate","valueType":"BIZ_DATE","format":"yyyyMMdd"}
            ]}}
            """));

        TargetTableMetadata target = new TargetTableMetadata(
            true,
            List.of(
                new TargetTableMetadata.TargetColumn("id", "decimal(19,0)", 0, 0, true, null, false, 1),
                new TargetTableMetadata.TargetColumn("logdate", "string", 0, 0, true, null, false, 2)
            ),
            List.of(new TargetTableMetadata.TargetPartition("logdate", "string")),
            Set.of(),
            Set.of()
        );
        EtlColumn id = new EtlColumn();
        id.setColumnName("id");
        id.setTargetType("decimal");
        id.setTargetTypeFull("decimal(19,0)");

        when(registry.resolve(table)).thenReturn(adapter);
        when(adapter.getType()).thenReturn("HDFS");
        when(adapter.inspectTable(table)).thenReturn(target);
        when(mappings.resolve(54L)).thenReturn(List.of(
            new ColumnMappingService.ResolvedColumnMapping(
                1L, "id", "id", 1, true, id, null)
        ));

        var report = service.check(table);

        assertTrue(report.findings().stream().noneMatch(finding ->
            "TARGET_EXTRA_COLUMN".equals(finding.code()) && "logdate".equals(finding.column())));
    }

    @Test
    void previewAndContractServiceComputeIdenticalFingerprintForPartitionedHiveTable() throws Exception
    {
        TargetTableMetadata target = new TargetTableMetadata(
            true,
            List.of(
                new TargetTableMetadata.TargetColumn("id", "bigint", 0, 0, true, null, false, 1),
                new TargetTableMetadata.TargetColumn("logdate", "string", 0, 0, true, null, false, 2)
            ),
            List.of(new TargetTableMetadata.TargetPartition("logdate", "string")),
            Set.of(),
            Set.of()
        );

        EtlSourceRepo sourceRepo = mock(EtlSourceRepo.class);
        TargetAdapterRegistry targetRegistry = mock(TargetAdapterRegistry.class);
        TargetAdapter targetAdapter = mock(TargetAdapter.class);
        SourceAdapterRegistry sourceRegistry = mock(SourceAdapterRegistry.class);
        SourceAdapter sourceAdapter = mock(SourceAdapter.class);

        EtlSource source = new EtlSource();
        source.setId(1);
        when(sourceRepo.findById(1)).thenReturn(Optional.of(source));
        when(sourceRegistry.resolve(source)).thenReturn(sourceAdapter);
        when(sourceAdapter.inspectSchema(any(), eq("src"), eq("orders"), eq(SchemaMode.PREVIEW)))
            .thenReturn(new SourceSchema(
                List.of(new SourceField("id", "bigint", "bigint", 0, 19, 0, "", false, true, "id", null)),
                List.of(), 0, false));
        when(targetRegistry.resolve(any(VwEtlTableWithSource.class))).thenReturn(targetAdapter);
        when(targetAdapter.getType()).thenReturn("HDFS");
        when(targetAdapter.inspectTable(any(VwEtlTableWithSource.class))).thenReturn(target);

        CredentialCipherService credentialCipherService = new CredentialCipherService(
            SecretCipher.fromRawKeys("t9K4mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT", null, null, null),
            JsonMapper.builder().build());
        CollectionSchemaPreviewService previewService =
            new CollectionSchemaPreviewService(sourceRepo, targetRegistry, sourceRegistry, credentialCipherService);
        TargetContractService contractService =
            new TargetContractService(targetRegistry, mock(ColumnMappingService.class));

        var options = JsonMapper.builder().build().readTree("""
            {"hdfs":{"partitionBindings":[
              {"name":"logdate","valueType":"BIZ_DATE","format":"yyyyMMdd"}
            ]}}
            """);
        var preview = previewService.preview(new CollectionSchemaPreviewRequest(
            1, "src", "orders", 10L, "ods", "orders", "EXTERNAL", options));

        assertEquals(contractService.fingerprint(target), preview.targetSchemaFingerprint());
    }
}
