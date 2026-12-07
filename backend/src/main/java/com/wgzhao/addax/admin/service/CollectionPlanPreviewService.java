package com.wgzhao.addax.admin.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.wgzhao.addax.admin.common.DbType;
import com.wgzhao.addax.admin.common.DorisTableOptions;
import com.wgzhao.addax.admin.common.SchemaManagementMode;
import com.wgzhao.addax.admin.common.TargetOptions;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.dto.CollectionPlanPreview;
import com.wgzhao.addax.admin.dto.CollectionSchemaPreview;
import com.wgzhao.addax.admin.dto.CollectionSchemaPreviewRequest;
import com.wgzhao.addax.admin.dto.SourceColumnMetadata;
import com.wgzhao.addax.admin.dto.TargetContractReport;
import com.wgzhao.addax.admin.dto.TargetTableMetadata;
import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.repository.EtlSourceRepo;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.source.ColumnTypeMapping;
import com.wgzhao.addax.admin.service.source.SourceAdapter;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.source.SourceField;
import com.wgzhao.addax.admin.common.TargetFamily;
import com.wgzhao.addax.admin.service.source.TypePurpose;
import com.wgzhao.addax.admin.service.impl.DorisTargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import com.wgzhao.addax.admin.utils.DbUtil;
import com.wgzhao.addax.admin.utils.DorisDdlUtil;
import com.wgzhao.addax.admin.utils.DorisDdlUtil.DorisDdlException;
import com.wgzhao.addax.admin.utils.DorisDdlUtil.PlannedColumn;
import com.wgzhao.addax.admin.utils.DorisDdlUtil.TablePlan;
import com.wgzhao.addax.admin.utils.RdbmsDdlUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.wgzhao.addax.admin.dto.TargetContractReport.ERROR;
import static com.wgzhao.addax.admin.dto.TargetContractReport.READY;
import static com.wgzhao.addax.admin.dto.TargetContractReport.WARNING;

/**
 * Builds the batch plan shown before creation. MANAGED mode describes the generated schema, while
 * EXTERNAL mode inspects the live target contract and never proposes target DDL.
 */
@Service
@RequiredArgsConstructor
public class CollectionPlanPreviewService
{
    private final CollectionSchemaPreviewService schemaPreviewService;
    private final TargetAdapterRegistry targetAdapterRegistry;
    private final EtlTargetRepo targetRepo;
    private final EtlSourceRepo sourceRepo;
    private final SourceAdapterRegistry sourceAdapterRegistry;
    private final DictService dictService;
    private final ObjectMapper objectMapper;
    private final CollectionScopeService collectionScopeService;

    public List<CollectionPlanPreview> preview(List<CollectionSchemaPreviewRequest> requests)
    {
        if (requests == null || requests.isEmpty())
        {
            throw new IllegalArgumentException("At least one collection plan is required");
        }
        return requests.stream().map(request -> {
            try
            {
                return previewOne(request);
            }
            catch (RuntimeException e)
            {
                String message = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
                TargetContractReport.Finding finding = TargetContractReport.Finding.error(
                    "PLAN_PREVIEW_FAILED", null, "preview", null, "目标计划预检失败: " + message);
                return build(request, ERROR, "BLOCKED", finding.message(), List.of(),
                    TargetTableMetadata.missing(), List.of(), List.of(), List.of(), null, null,
                    List.of(finding));
            }
        }).toList();
    }

    private CollectionPlanPreview previewOne(CollectionSchemaPreviewRequest request)
    {
        SchemaManagementMode mode = SchemaManagementMode.from(request.schemaManagementMode());
        if (mode == SchemaManagementMode.EXTERNAL)
        {
            return externalPreview(request);
        }
        if (!targetAdapterRegistry.resolve(toTable(request)).supportsManagedSchema())
        {
            TargetContractReport.Finding finding = TargetContractReport.Finding.error(
                "TARGET_MANAGED_UNSUPPORTED", null, "EXTERNAL", "MANAGED",
                "该目标端当前仅支持外部表（EXTERNAL）：目标表需由数仓/DBA 创建，平台只做契约校验与写入");
            return build(request, ERROR, "BLOCKED", finding.message(), List.of(),
                TargetTableMetadata.missing(), List.of(), List.of(), List.of(), null, null,
                List.of(finding));
        }
        return managedPreview(request);
    }

    private CollectionPlanPreview externalPreview(CollectionSchemaPreviewRequest request)
    {
        CollectionSchemaPreview preview = schemaPreviewService.preview(request);
        List<TargetContractReport.Finding> findings = new ArrayList<>(preview.findings());
        TargetContractReport.Finding existing = existingDefinitionFinding(request);
        if (existing != null)
        {
            findings.add(0, existing);
        }
        preview.suggestions().stream()
            .map(CollectionSchemaPreview.MappingSuggestion::finding)
            .filter(java.util.Objects::nonNull)
            .forEach(findings::add);
        String status = status(findings);
        String action = preview.targetTable().exists() ? "VALIDATE_EXTERNAL" : "BLOCKED";
        List<CollectionPlanPreview.PlannedTargetColumn> columns = preview.targetTable().columns().stream()
            .map(column -> new CollectionPlanPreview.PlannedTargetColumn(
                column.name(), null, column.type(), column.nullable(), false, null,
                "EXISTING", column.ordinal()))
            .toList();
        return build(request, status, action, summary(status, findings), preview.sourceColumns(),
            preview.targetTable(), columns, preview.targetTable().partitions(), preview.suggestions(),
            preview.targetSchemaFingerprint(), null, findings);
    }

    private CollectionPlanPreview managedPreview(CollectionSchemaPreviewRequest request)
    {
        List<SourceColumnMetadata> sourceColumns = schemaPreviewService.inspectSourceColumns(
            request.sourceId(), request.sourceDb(), request.sourceTable());
        VwEtlTableWithSource table = toTable(request);
        TargetAdapter adapter = targetAdapterRegistry.resolve(table);
        TargetTableMetadata actual = adapter.inspectTable(table);
        List<TargetContractReport.Finding> findings = new ArrayList<>();
        TargetContractReport.Finding existing = existingDefinitionFinding(request);
        if (existing != null)
        {
            findings.add(existing);
        }
        TargetContractReport.Finding constantUnsupported = unsupportedConstantFinding(
            request, adapter, sourceColumns);
        if (constantUnsupported != null)
        {
            findings.add(constantUnsupported);
        }
        List<CollectionPlanPreview.PlannedTargetColumn> planned =
            planColumns(request, adapter, sourceColumns, findings);
        List<CollectionSchemaPreview.MappingSuggestion> mappings = planned.stream()
            .filter(column -> column.sourceColumnName() != null)
            .map(column -> new CollectionSchemaPreview.MappingSuggestion(
                column.sourceColumnName(), column.name(), false, sourceType(
                    sourceColumns, column.sourceColumnName()), column.type(), null))
            .toList();
        String ddl = buildManagedDdl(request, adapter, planned, findings);
        String action = actual.exists() ? "UPDATE_TABLE" : "CREATE_TABLE";
        if (actual.exists())
        {
            findings.add(TargetContractReport.Finding.warning(
                "MANAGED_TARGET_EXISTS", null, "managed", "exists",
                "目标表已存在，确认后将按计划补充或调整由平台管理的字段"));
        }
        String status = status(findings);
        return build(request, status, action, summary(status, findings), sourceColumns, actual, planned,
            plannedPartitions(request, adapter), mappings, null, ddl, findings);
    }

    /**
     * A target table that exists is not the same thing as a collection definition for this route.
     * Report the definition explicitly so the wizard does not tell the user "already collected" based
     * on target metadata alone.
     */
    private TargetContractReport.Finding existingDefinitionFinding(CollectionSchemaPreviewRequest request)
    {
        CollectionScopeService.Definition existing = collectionScopeService.findDefinition(
            request.sourceId(), request.sourceDb(), request.sourceTable(),
            request.targetId(), request.targetDb());
        if (existing == null)
        {
            return null;
        }
        if (existing.active())
        {
            return TargetContractReport.Finding.error("SOURCE_ALREADY_COLLECTED", null, "collection", null,
                "该源表已在目标端采集（采集表 ID " + existing.id() + "），不能重复创建");
        }
        return TargetContractReport.Finding.error("SOURCE_DEFINITION_RETIRED", null, "collection", null,
            "该源表存在已退役定义（采集表 ID " + existing.id() + "），请先恢复");
    }

    private CollectionPlanPreview build(
        CollectionSchemaPreviewRequest request,
        String status,
        String action,
        String summary,
        List<SourceColumnMetadata> sourceColumns,
        TargetTableMetadata actual,
        List<CollectionPlanPreview.PlannedTargetColumn> plannedColumns,
        List<TargetTableMetadata.TargetPartition> plannedPartitions,
        List<CollectionSchemaPreview.MappingSuggestion> mappings,
        String fingerprint,
        String planDdl,
        List<TargetContractReport.Finding> findings)
    {
        return new CollectionPlanPreview(
            request.sourceDb(),
            request.sourceTable(),
            request.targetDb(),
            request.targetTable(),
            request.schemaManagementMode(),
            status,
            action,
            summary,
            sourceColumns,
            actual,
            plannedColumns,
            plannedPartitions,
            mappings,
            fingerprint,
            request.targetOptions(),
            planDdl,
            findings);
    }

    private List<CollectionPlanPreview.PlannedTargetColumn> planColumns(
        CollectionSchemaPreviewRequest request, TargetAdapter adapter, List<SourceColumnMetadata> sourceColumns,
        List<TargetContractReport.Finding> findings)
    {
        boolean doris = DorisTargetAdapter.TYPE.equalsIgnoreCase(adapter.getType());
        // Resolve source/target facts once per preview: doing it inside the per-column mapping made
        // a 50-column preview issue 50 identical source and target lookups.
        SourceAdapter sourceAdapter = resolveSourceAdapter(request);
        boolean nonRdbmsSource = sourceAdapter != null
            && !SourceAdapterRegistry.RDBMS_TYPE.equals(sourceAdapter.getType());
        // Doris plans from its own type set and a Hive target fed by an RDBMS source reads the
        // dictionary, so the target lookup is only needed on the other branches.
        DbType dialect = DorisTargetAdapter.TYPE.equalsIgnoreCase(adapter.getType()) ? null
            : (nonRdbmsSource || adapter.getFamily() != TargetFamily.HDFS)
                ? targetDialect(request.targetId()) : null;
        Map<String, String> hiveMapping = dictService.getHiveTypeMapping();
        List<CollectionPlanPreview.PlannedTargetColumn> columns = new ArrayList<>();
        int ordinal = 0;
        for (SourceColumnMetadata source : sourceColumns)
        {
            // A Doris source key drives the key model; the RDBMS createPrimaryKey switch is a separate
            // option and must not hide the primary key from the Doris planner.
            boolean primaryKey = adapter.getFamily() == TargetFamily.RDBMS
                && (doris ? Boolean.TRUE.equals(source.primaryKey())
                    : createPrimaryKey(request.targetOptions()) && source.primaryKey());
            String targetName = source.suggestedTargetName() == null || source.suggestedTargetName().isBlank()
                ? source.name() : source.suggestedTargetName();
            columns.add(new CollectionPlanPreview.PlannedTargetColumn(
                targetName, source.name(),
                targetType(request, adapter, source, findings, sourceAdapter, dialect, hiveMapping),
                source.nullable(), primaryKey, source.comment(), "SOURCE", ++ordinal));
        }
        if (adapter.getFamily() == TargetFamily.RDBMS)
        {
            String businessDateColumn = businessDateColumn(request.targetOptions());
            if (businessDateColumn != null && columns.stream()
                .noneMatch(column -> businessDateColumn.equalsIgnoreCase(column.name())))
            {
                columns.add(new CollectionPlanPreview.PlannedTargetColumn(
                    businessDateColumn, null, "varchar(8)", false, false, "业务日期",
                    "BUSINESS_DATE", ++ordinal));
            }
        }
        return columns;
    }

    private SourceAdapter resolveSourceAdapter(CollectionSchemaPreviewRequest request)
    {
        if (request.sourceId() == null)
        {
            return null;
        }
        EtlSource etlSource = sourceRepo.findById(request.sourceId()).orElse(null);
        return etlSource == null ? null : sourceAdapterRegistry.resolve(etlSource);
    }

    private String targetType(CollectionSchemaPreviewRequest request, TargetAdapter adapter,
        SourceColumnMetadata source, List<TargetContractReport.Finding> findings,
        SourceAdapter sourceAdapter, DbType dialect, Map<String, String> hiveMapping)
    {
        if (DorisTargetAdapter.TYPE.equalsIgnoreCase(adapter.getType()))
        {
            // Doris has its own type set; the MySQL-compatible URL must not pick MySQL spellings
            // such as tinyint(1) or longtext, which Doris rejects.
            if (sourceAdapter != null && !SourceAdapterRegistry.RDBMS_TYPE.equals(sourceAdapter.getType()))
            {
                SourceField field = new SourceField(source.name(), source.type(), source.type(),
                    source.size(), source.precision(), source.scale(), source.comment(),
                    source.nullable(), source.primaryKey(), source.suggestedTargetName(),
                    source.sourceMeta());
                ColumnTypeMapping mapping = sourceAdapter.mapColumnType(field, TargetFamily.RDBMS,
                    DbType.MYSQL, TypePurpose.PLANNED_DDL);
                String provided = DorisDdlUtil.normalizeProvidedType(mapping.targetTypeFull());
                if (provided != null)
                {
                    return provided;
                }
            }
            try
            {
                return DorisDdlUtil.renderType(source.type(), source.size(),
                    source.precision() == null ? source.size() : source.precision(),
                    source.scale() == null ? 0 : source.scale());
            }
            catch (DorisDdlException e)
            {
                findings.add(TargetContractReport.Finding.error(
                    "TARGET_DORIS_TYPE_UNSUPPORTED", source.name(), source.type(), null, e.getMessage()));
                return "unsupported";
            }
        }
        if (sourceAdapter != null && !SourceAdapterRegistry.RDBMS_TYPE.equals(sourceAdapter.getType()))
        {
            TargetFamily family = adapter.getFamily();
            SourceField field = new SourceField(source.name(), source.type(), source.type(),
                source.size(), source.precision(), source.scale(), source.comment(),
                source.nullable(), source.primaryKey(), source.suggestedTargetName(),
                source.sourceMeta());
            ColumnTypeMapping mapping = sourceAdapter.mapColumnType(field, family,
                dialect, TypePurpose.PLANNED_DDL);
            return mapping.targetTypeFull();
        }
        if (adapter.getFamily() != TargetFamily.HDFS)
        {
            return RdbmsDdlUtil.renderType(dialect, source.type(),
                source.size(), source.precision() == null ? source.size() : source.precision(),
                source.scale() == null ? 0 : source.scale());
        }
        String mapped = hiveMapping.getOrDefault(source.type().toLowerCase(Locale.ROOT), "string");
        if ("decimal".equalsIgnoreCase(mapped))
        {
            int precision = source.size();
            int scale = source.scale() == null ? 0 : source.scale();
            return "decimal(" + precision + "," + scale + ")";
        }
        return mapped;
    }

    private List<TargetTableMetadata.TargetPartition> plannedPartitions(
        CollectionSchemaPreviewRequest request, TargetAdapter adapter)
    {
        if (adapter.getFamily() != TargetFamily.HDFS)
        {
            return List.of();
        }
        return TargetOptions.hdfsPartitionBindings(request.targetOptions()).stream()
            .map(binding -> new TargetTableMetadata.TargetPartition(binding.name(), "string"))
            .toList();
    }

    private String buildManagedDdl(CollectionSchemaPreviewRequest request, TargetAdapter adapter,
        List<CollectionPlanPreview.PlannedTargetColumn> columns,
        List<TargetContractReport.Finding> findings)
    {
        if (DorisTargetAdapter.TYPE.equalsIgnoreCase(adapter.getType()))
        {
            return buildDorisDdl(request, columns, findings);
        }
        if (adapter.getFamily() != TargetFamily.RDBMS)
        {
            String partitions = plannedPartitions(request, adapter).isEmpty()
                ? ""
                : "\nPARTITIONED BY (" + plannedPartitions(request, adapter).stream()
                    .map(partition -> "`" + partition.name() + "` " + partition.type())
                    .reduce((a, b) -> a + ", " + b).orElse("") + ")";
            return "CREATE EXTERNAL TABLE `" + request.targetDb() + "`.`" + request.targetTable() + "` (\n"
                + columns.stream()
                    .map(column -> "  `" + column.name() + "` " + column.type())
                    .reduce((a, b) -> a + ",\n" + b).orElse("")
                + "\n)" + partitions;
        }
        DbType dialect = targetDialect(request.targetId());
        List<String> definitions = new ArrayList<>();
        for (CollectionPlanPreview.PlannedTargetColumn column : columns)
        {
            definitions.add(RdbmsDdlUtil.columnDefinition(dialect, column.name(), column.type(),
                !column.nullable(), column.comment()));
        }
        String tableRef = RdbmsDdlUtil.tableRef(dialect, request.targetDb(), request.targetTable());
        List<String> primaryKeys = columns.stream()
            .filter(CollectionPlanPreview.PlannedTargetColumn::primaryKey)
            .map(CollectionPlanPreview.PlannedTargetColumn::name)
            .toList();
        String createTable = RdbmsDdlUtil.createTableIfNotExists(
            dialect, tableRef, definitions, primaryKeys, null);
        if (dialect == DbType.MYSQL && request.targetDb() != null && !request.targetDb().isBlank())
        {
            return RdbmsDdlUtil.createDatabaseIfNotExists(dialect, request.targetDb()) + ";\n\n" + createTable;
        }
        return createTable;
    }

    /**
     * Doris DDL is planned by the same utility the adapter executes, so the drawer shows the exact
     * statement that create/update will run.
     */
    private String buildDorisDdl(CollectionSchemaPreviewRequest request,
        List<CollectionPlanPreview.PlannedTargetColumn> columns,
        List<TargetContractReport.Finding> findings)
    {
        if (columns.stream().anyMatch(column -> "unsupported".equalsIgnoreCase(column.type())))
        {
            // The per-column finding already blocks the plan; do not render a statement with a
            // placeholder type.
            return null;
        }
        List<PlannedColumn> planned = columns.stream()
            .map(column -> new PlannedColumn(column.name(), column.type(), column.nullable(),
                Boolean.TRUE.equals(column.primaryKey()), column.comment(), column.role()))
            .toList();
        try
        {
            TablePlan plan = DorisDdlUtil.planTable(request.targetDb(), request.targetTable(), planned,
                DorisTableOptions.from(request.targetOptions()), null);
            for (String warning : plan.warnings())
            {
                findings.add(TargetContractReport.Finding.warning(
                    "TARGET_DORIS_PLAN_WARNING", null, null, null, warning));
            }
            return plan.ddl();
        }
        catch (DorisDdlException e)
        {
            findings.add(TargetContractReport.Finding.error(
                "TARGET_DORIS_DDL_UNSUPPORTED", e.column(), null, null, e.getMessage()));
            return null;
        }
        catch (ApiException e)
        {
            findings.add(TargetContractReport.Finding.error(
                "TARGET_DORIS_OPTION_INVALID", null, null, null, e.getMessage()));
            return null;
        }
    }

    private DbType targetDialect(Long targetId)
    {
        EtlTarget target = targetRepo.findById(targetId).orElse(null);
        if (target == null || target.getConnectConfig() == null || target.getConnectConfig().isBlank())
        {
            return DbType.RDBMS;
        }
        try
        {
            JsonNode node = objectMapper.readTree(target.getConnectConfig());
            JsonNode url = node.get("url");
            return url == null || url.asText().isBlank() ? DbType.RDBMS : DbUtil.getDbType(url.asText());
        }
        catch (Exception ignored)
        {
            return DbType.RDBMS;
        }
    }

    private VwEtlTableWithSource toTable(CollectionSchemaPreviewRequest request)
    {
        VwEtlTableWithSource table = new VwEtlTableWithSource();
        table.setSourceDb(request.sourceDb());
        table.setSourceTable(request.sourceTable());
        table.setTargetId(request.targetId());
        table.setTargetDb(request.targetDb());
        table.setTargetTable(request.targetTable());
        table.setTargetOptions(request.targetOptions());
        table.setSchemaManagementMode(SchemaManagementMode.from(request.schemaManagementMode()));
        return table;
    }

    /**
     * An engine without constant columns cannot supply a target business date that is not backed by
     * a source field. Report it in the preview instead of letting the job writer fail later with a
     * positional column mismatch.
     */
    private TargetContractReport.Finding unsupportedConstantFinding(
        CollectionSchemaPreviewRequest request, TargetAdapter targetAdapter,
        List<SourceColumnMetadata> sourceColumns)
    {
        if (targetAdapter.getFamily() != TargetFamily.RDBMS)
        {
            return null;
        }
        String businessDateColumn = businessDateColumn(request.targetOptions());
        if (businessDateColumn == null)
        {
            return null;
        }
        boolean mappedBySource = sourceColumns.stream()
            .anyMatch(column -> businessDateColumn.equalsIgnoreCase(column.name()));
        if (mappedBySource || request.sourceId() == null)
        {
            return null;
        }
        EtlSource source = sourceRepo.findById(request.sourceId()).orElse(null);
        if (source == null)
        {
            return null;
        }
        SourceAdapter sourceAdapter = sourceAdapterRegistry.resolve(source);
        if (sourceAdapter.capabilities().constantColumns())
        {
            return null;
        }
        return TargetContractReport.Finding.error("SOURCE_CONSTANT_UNSUPPORTED", businessDateColumn,
            "constant", null, "采集源 " + sourceAdapter.getType()
                + " 不支持常量列，快照业务日期列 " + businessDateColumn + " 必须由源字段映射提供");
    }

    private String businessDateColumn(JsonNode targetOptions)
    {
        if (targetOptions == null || !targetOptions.has("rdbms"))
        {
            return null;
        }
        JsonNode value = targetOptions.path("rdbms").path("businessDateColumn");
        return value.isTextual() && !value.asText().isBlank() ? value.asText().trim() : null;
    }

    private boolean createPrimaryKey(JsonNode targetOptions)
    {
        if (targetOptions == null || !targetOptions.has("rdbms"))
        {
            return false;
        }
        JsonNode value = targetOptions.path("rdbms").path("createPrimaryKey");
        return value.isBoolean() ? value.asBoolean() : true;
    }

    private String sourceType(List<SourceColumnMetadata> columns, String sourceName)
    {
        return columns.stream()
            .filter(column -> column.name().equalsIgnoreCase(sourceName))
            .map(SourceColumnMetadata::type)
            .findFirst()
            .orElse(null);
    }

    private String status(List<TargetContractReport.Finding> findings)
    {
        if (findings.stream().anyMatch(finding -> ERROR.equals(finding.severity())))
        {
            return ERROR;
        }
        return findings.isEmpty() ? READY : WARNING;
    }

    private String summary(String status, List<TargetContractReport.Finding> findings)
    {
        if (findings.isEmpty())
        {
            return "目标计划校验通过";
        }
        return findings.stream()
            .map(TargetContractReport.Finding::message)
            .limit(3)
            .reduce((a, b) -> a + "; " + b)
            .orElse(status);
    }
}
