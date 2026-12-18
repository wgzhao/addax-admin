package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.common.JourKind;
import com.wgzhao.addax.admin.dto.TargetTableMetadata;
import com.wgzhao.addax.admin.model.EtlColumn;
import com.wgzhao.addax.admin.model.EtlJour;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import com.wgzhao.addax.admin.security.JobCredentialInjector;
import com.wgzhao.addax.admin.service.CalendarService;
import com.wgzhao.addax.admin.service.DictService;
import com.wgzhao.addax.admin.service.EtlJourService;
import com.wgzhao.addax.admin.service.RefreshTiming;
import com.wgzhao.addax.admin.service.RunDateContext;
import com.wgzhao.addax.admin.service.SystemConfigService;
import com.wgzhao.addax.admin.service.target.JdbcTargetSupport.ColumnMeta;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.wgzhao.addax.admin.common.Constants.DELETED_PLACEHOLDER_PREFIX;

/**
 * Shared skeleton for {@link TargetAdapter} implementations.
 *
 * <p>Holds the writer-job date-context delegation chain, refresh-stage timing for {@link #getMaxValue},
 * connection placeholder rendering, journaled ALTER execution, and small column metadata helpers so
 * concrete adapters stay focused on target-specific DDL and writer logic.</p>
 */
@Slf4j
public abstract class AbstractTargetAdapter
    implements TargetAdapter
{
    protected final EtlTargetRepo etlTargetRepo;
    protected final DictService dictService;
    protected final CalendarService calendarService;
    protected final SystemConfigService configService;
    protected final EtlJourService jourService;
    protected final ObjectMapper objectMapper;

    protected AbstractTargetAdapter(
        EtlTargetRepo etlTargetRepo,
        DictService dictService,
        CalendarService calendarService,
        SystemConfigService configService,
        EtlJourService jourService,
        ObjectMapper objectMapper)
    {
        this.etlTargetRepo = etlTargetRepo;
        this.dictService = dictService;
        this.calendarService = calendarService;
        this.configService = configService;
        this.jourService = jourService;
        this.objectMapper = objectMapper;
    }

    @Override
    public final Object getMaxValue(VwEtlTableWithSource table, String columnName, String partValue)
    {
        long stageStart = System.nanoTime();
        try {
            return lookupMaxValue(table, columnName, partValue);
        }
        finally {
            RefreshTiming.add(RefreshTiming.Stage.MAX_VALUE, System.nanoTime() - stageStart);
        }
    }

    protected abstract Object lookupMaxValue(VwEtlTableWithSource table, String columnName, String partValue);

    @Override
    public String buildWriterJob(VwEtlTableWithSource table)
    {
        return buildWriterJobForDate(table, calendarService.contextForTable(table.getCalendar()));
    }

    @Override
    public String buildWriterJobForDate(VwEtlTableWithSource table, LocalDate targetDate)
    {
        return buildWriterJobForDate(table, calendarService.contextForRun(table.getCalendar(), targetDate));
    }

    @Override
    public String buildWriterJobForDate(VwEtlTableWithSource table, RunDateContext context)
    {
        return buildWriterJobForDate(table, context, LocalDateTime.now());
    }

    protected String resolveWriterTemplateKey(VwEtlTableWithSource table)
    {
        if (table == null || table.getTargetId() == null) {
            return null;
        }
        return etlTargetRepo.findById(table.getTargetId())
            .map(target -> target.getWriterTemplateKey())
            .orElse(null);
    }

    protected void fillConnectionPlaceholders(Map<String, String> values, VwEtlTableWithSource table)
    {
        if (table == null || table.getTargetId() == null) {
            return;
        }
        etlTargetRepo.findById(table.getTargetId()).ifPresent(target -> {
            String config = target.getConnectConfig();
            if (config == null || config.isBlank()) {
                return;
            }
            try {
                JsonNode node = objectMapper.readTree(config);
                putIfPresent(values, "jdbcUrl", node, "url");
                putIfPresent(values, "username", node, "username");
                // Persisted templates hold only the placeholder; real passwords are injected into
                // the JSON AST immediately before launching Addax.
                values.put("password", JobCredentialInjector.TARGET_PASSWORD_PLACEHOLDER);
            }
            catch (Exception e) {
                log.warn("Invalid connect_config for target {}, ignore placeholders: {}", table.getTargetId(), e.getMessage());
            }
        });
    }

    private void putIfPresent(Map<String, String> values, String key, JsonNode node, String nodeKey)
    {
        JsonNode n = node.get(nodeKey);
        if (n != null && !n.isNull()) {
            String v = n.asText();
            if (v != null && !v.isBlank()) {
                values.put(key, v);
            }
        }
    }

    protected void executeAlterDdl(Connection conn, VwEtlTableWithSource etlTable, String ddl)
    {
        EtlJour jour = jourService.addJour(etlTable.getId(), JourKind.UPDATE_TABLE, ddl);
        try (Statement stmt = conn.createStatement()) {
            log.info("Applying {} alter for tid={} ({}.{}): {}",
                getType().toLowerCase(java.util.Locale.ROOT), etlTable.getId(),
                etlTable.getTargetDb(), etlTable.getTargetTable(), ddl);
            stmt.execute(ddl);
            jourService.successJour(jour);
        }
        catch (SQLException e) {
            log.error("Failed to apply {} alter for tid={} ({}.{}): {}", getType(), etlTable.getId(),
                etlTable.getTargetDb(), etlTable.getTargetTable(), ddl, e);
            jourService.failJour(jour, e.getMessage());
        }
    }

    protected void warnTarget(VwEtlTableWithSource etlTable, String message)
    {
        log.warn("{} target tid={} ({}.{}): {}", getType(), etlTable.getId(),
            etlTable.getTargetDb(), etlTable.getTargetTable(), message);
    }

    protected static String activeName(EtlColumn column)
    {
        String name = column.getColumnName();
        if (name != null && name.startsWith(DELETED_PLACEHOLDER_PREFIX)) {
            return name.substring(DELETED_PLACEHOLDER_PREFIX.length());
        }
        return name;
    }

    protected static String normalizeColumn(String column)
    {
        return column == null || column.isBlank() ? null : column.trim();
    }

    protected static List<TargetTableMetadata.TargetColumn> toTargetColumns(Map<String, ColumnMeta> described)
    {
        List<TargetTableMetadata.TargetColumn> columns = new ArrayList<>(described.size());
        int ordinal = 0;
        for (ColumnMeta meta : described.values()) {
            columns.add(new TargetTableMetadata.TargetColumn(
                meta.name(), meta.typeName(), meta.size(), meta.scale(), meta.nullable(),
                meta.defaultValue(), meta.autoIncrement(), ++ordinal));
        }
        return columns;
    }
}
