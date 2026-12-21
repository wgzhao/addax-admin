package com.wgzhao.addax.admin.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.wgzhao.addax.admin.common.JourKind;
import com.wgzhao.addax.admin.common.TableStatus;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.event.SourceUpdatedEvent;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.exception.IncrementalPositionUnavailableException;
import com.wgzhao.addax.admin.model.EtlJob;
import com.wgzhao.addax.admin.model.EtlJour;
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
import com.wgzhao.addax.admin.security.SecretCryptoException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.source.ReaderJobContext;
import com.wgzhao.addax.admin.service.source.SourceAdapter;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.common.TargetFamily;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.text.StringSubstitutor;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;


/**
 * 采集任务内容服务类，负责采集任务的模板生成与更新等相关操作
 */
@Service
@Slf4j
@AllArgsConstructor
public class JobContentService
{

    /** Date placeholders left after generation, used to surface unknown/misspelled variables. */
    private static final Pattern DATE_VARIABLE_PATTERN =
        Pattern.compile("\\$\\{((?:biz|curr|nature|work|trade)_\\w+)}");

    private final EtlJobRepo jobRepo;
    private final EtlTableRepo tableRepo;
    private final ColumnService columnService;
    private final ColumnMappingService columnMappingService;
    private final EtlJourService jourService;
    private final VwEtlTableWithSourceRepo vwEtlTableWithSourceRepo;
    private final SystemConfigService configService;
    private final TargetAdapterRegistry targetAdapterRegistry;
    private final StatService statService;
    private final ObjectMapper objectMapper;
    private final CalendarService calendarService;
    private final SourceAdapterRegistry sourceAdapterRegistry;
    private final CollectionScopeService collectionScopeService;
    private final EtlTargetRepo etlTargetRepo;
    private final CredentialCipherService credentialCipherService;
    private final PluginConfigSecretValidator pluginConfigSecretValidator;
    private final JobCredentialInjector jobCredentialInjector;

    /**
     * 获取指定采集表的采集任务模板内容
     *
     * @param tid 采集表 ID
     * @return 采集任务模板内容（JSON字符串），若不存在则返回null
     */
    public String getJobContent(long tid)
    {
        return jobRepo.findById(tid).map(EtlJob::getJob).orElse(null);
    }

    /**
     * Whether the cached template is reusable for this run: it must have been rendered for the
     * same business date and the same collection calendar. A calendar change keeps the date but
     * changes the explicit nature/work/trade values, so the date alone is not enough.
     */
    public boolean isCacheValid(long tid, LocalDate date, String calendar)
    {
        return jobRepo.findById(tid)
            .map(job -> date.equals(job.getGeneratedForDate())
                && Objects.equals(calendar, job.getGeneratedCalendar()))
            .orElse(false);
    }

    /**
     * Render a job for an explicit run context. A normal regeneration passes {@code persist=true} so
     * the cache records the date it was built for; a fillback passes {@code false} so a historical
     * run can never overwrite the template for the current period.
     */
    public String getJobContentForContext(long tid, RunDateContext context, LocalDateTime clock, boolean persist)
    {
        VwEtlTableWithSource etlTable = vwEtlTableWithSourceRepo.findById(tid).orElse(null);
        if (etlTable == null) {
            log.warn("Table view not found for template generation, tid={}", tid);
            return null;
        }
        return buildJob(etlTable, context, clock, persist ? null : context.effective(), persist);
    }

    /**
     * Resolves a validated placeholder template from cache, or renders and persists one on demand
     * using the same rules as {@link com.wgzhao.addax.admin.service.impl.EtlExecutionPipeline}.
     * Used by {@code GET /tables/{id}/addax-job} when a table has never executed yet (e.g. right
     * after V0013 purged legacy plaintext caches).
     */
    private static final String DEFAULT_RENDER_FAILURE_MSG =
        "生成采集任务模板失败：请检查采集源、目标端连接及作业模板配置后重试";
    private static final String INCREMENTAL_POSITION_UNAVAILABLE_MSG =
        "目标端增量位点不可用，请检查目标端连接或按业务日期补采";

    public String resolveOrRenderPlaceholderTemplate(long tid)
    {
        VwEtlTableWithSource etlTable = vwEtlTableWithSourceRepo.findById(tid)
            .orElseThrow(() -> new ApiException(404, "采集表不存在"));
        LocalDateTime clock = LocalDateTime.now();
        RunDateContext context = calendarService.contextForTable(
            etlTable.getCalendar(), clock.toLocalDate(), clock.toLocalTime());
        if (isCacheValid(tid, context.effective(), etlTable.getCalendar())) {
            String cached = getJobContent(tid);
            if (jobCredentialInjector.validateCachedTemplate(cached).valid()) {
                return cached;
            }
        }
        try {
            return buildJob(etlTable, context, clock, null, true);
        }
        catch (PluginSecretConflictException | SecretCryptoException ex) {
            throw ex;
        }
        catch (ApiException ex) {
            if (containsChinese(ex.getMessage())) {
                throw ex;
            }
            log.warn("Failed to render placeholder job template for tid={} (code={}): {}",
                tid, ex.getCode(), ex.getMessage());
            throw new ApiException(ex.getCode(), DEFAULT_RENDER_FAILURE_MSG);
        }
        catch (IncrementalPositionUnavailableException ex) {
            log.warn("Incremental position unavailable while rendering placeholder template for tid={}: {}",
                tid, ex.getMessage());
            throw new ApiException(400, INCREMENTAL_POSITION_UNAVAILABLE_MSG);
        }
        catch (RuntimeException ex) {
            log.warn("Failed to render placeholder job template for tid={}", tid, ex);
            if (containsChinese(ex.getMessage())) {
                throw new ApiException(500, "生成采集任务模板失败：" + ex.getMessage().trim());
            }
            throw new ApiException(500, DEFAULT_RENDER_FAILURE_MSG);
        }
    }

    private static boolean containsChinese(String text)
    {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            Character.UnicodeScript script = Character.UnicodeScript.of(text.charAt(i));
            if (script == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }

    private String buildJob(VwEtlTableWithSource etlTable, RunDateContext context, LocalDateTime clock,
        LocalDate fillbackDate, boolean persist)
    {
        Map<String, String> dateValues = configService.getDateValues(context, clock);
        // For fillback, use the previous business day of the requested date as the last position the
        // source can already hold. It also skips the strict target MAX lookup: a historical date may
        // legitimately have no target data yet.
        LocalDate overrideLastEtlDate = fillbackDate == null ? null
            : calendarService.previousBusinessDay(etlTable.getCalendar(), fillbackDate);

        Map<String, String> values = new HashMap<>();
        values.put("reader", buildReaderJob(etlTable, dateValues, overrideLastEtlDate));
        values.put("writer", targetAdapterRegistry.resolve(etlTable)
            .buildWriterJobForDate(etlTable, context, clock));

        String jobTemplate = resolveJobTemplate(etlTable);
        String job = new StringSubstitutor(values).replace(jobTemplate);
        job = mergePluginConfigIntoJob(job, etlTable);
        job = substituteDateVariables(job, dateValues, etlTable.getId());
        if (persist) {
            saveJob(etlTable.getId(), etlTable.getCalendar(), job, context.effective());
        }
        return job;
    }

    private void saveJob(long tid, String calendar, String job, LocalDate generatedForDate)
    {
        EtlJob etlJob = jobRepo.findById(tid).orElseGet(() -> {
            EtlJob created = new EtlJob();
            created.setTid(tid);
            return created;
        });
        etlJob.setJob(job);
        etlJob.setGeneratedForDate(generatedForDate);
        etlJob.setGeneratedCalendar(calendar);
        jobRepo.save(etlJob);
    }

    /**
     * 更新采集任务的json模板
     * 扫描tb_imp_etl任务，生成addax采集需要的json模板，并写入tb_imp_etl_job表
     * 可定期运行，确保tb_imp_etl_job表中的json内容最新
     *
     * @param etlTable 采集表视图对象
     * @return 任务结果
     */
    public TaskResultDto updateJob(VwEtlTableWithSource etlTable)
    {
        if (etlTable == null) {
            return TaskResultDto.failure("没有指定采集任务", 0);
        }
        return updateJob(etlTable, calendarService.contextForTable(etlTable.getCalendar()), LocalDateTime.now());
    }

    /**
     * Generate and persist the template for an explicit context. A refresh round pins one clock so
     * tables refreshed around the switch time cannot be stamped with two different dates.
     */
    public TaskResultDto updateJob(VwEtlTableWithSource etlTable, RunDateContext context, LocalDateTime clock)
    {
        if (etlTable == null) {
            return TaskResultDto.failure("没有指定采集任务", 0);
        }
        log.debug("Updating job template for tid={} ({}.{})",
            etlTable.getId(), etlTable.getTargetDb(), etlTable.getTargetTable());
        EtlJour etlJour = jourService.addJour(etlTable.getId(), JourKind.ADDAX_JOB, null);
        try {
            buildJob(etlTable, context, clock, null, true);
            jourService.successJour(etlJour);
            log.info("Updated job template for tid={} ({}.{})",
                etlTable.getId(), etlTable.getTargetDb(), etlTable.getTargetTable());
            return TaskResultDto.success("更新采集任务模板成功", 0);
        }
        catch (IncrementalPositionUnavailableException e) {
            // Every caller must leave the table non-runnable, not only the day-cut refresh: the
            // manual "regenerate job" endpoints and the source-change listener reach this method
            // directly, and a table keeping its previous template there would still be collected
            // from a position nobody has verified. The status write stands on its own transaction
            // so a later rollback in the caller cannot undo it.
            jourService.failJour(etlJour, e.getMessage());
            tableRepo.markUpdateSchema(etlTable.getId());
            throw e;
        }
        catch (RuntimeException e) {
            // Previously an exception here left the journal row looking successful and the table
            // in a failed state with no evidence at all.
            jourService.failJour(etlJour, e.getMessage() == null ? "生成采集任务模板失败" : e.getMessage());
            throw e;
        }
    }

    /**
     * Pick the main job template by target family. The R2H and R2R templates are structurally identical;
     * keeping them separate lets RDBMS targets tune their own speed/setting without touching HDFS jobs.
     * The family comes from the same resolver the adapter registry uses, so the template and adapter
     * never disagree (e.g. writer key wR with a stale target_type).
     */
    private String resolveJobTemplate(VwEtlTableWithSource etlTable)
    {
        TargetFamily family = targetAdapterRegistry.resolve(etlTable).getFamily();
        if (family == TargetFamily.HDFS)
        {
            return configService.getRdbms2HdfsJobTemplate();
        }
        return configService.getRdbms2RdbmsJobTemplate();
    }

    /**
     * The reader fragment is already final when this runs: the source adapter merged its per-table
     * reader config (MongoDB even combines a custom query with the generated one). Merging it again
     * here would overwrite that combination, so only the writer is merged.
     */
    private String mergePluginConfigIntoJob(String job, VwEtlTableWithSource etlTable)
    {
        JsonNode writerConfig = etlTable.getWriterPluginConfig();
        if (writerConfig == null || writerConfig.isNull()) {
            return job;
        }
        writerConfig = pluginConfigSecretValidator.reconcileForRender(
            writerConfig,
            PluginConfigSecretValidator.WRITER_ROOT,
            () -> resolveEffectiveWriterPassword(etlTable),
            etlTable.getId(),
            tableLabel(etlTable)
        );
        try {
            JsonNode root = objectMapper.readTree(job);
            JsonNode contentNode = root.path("job").path("content");
            if (!(contentNode instanceof ObjectNode contentObject)) {
                log.warn("Unexpected job template structure: missing job.content object, tid={}", etlTable.getId());
                return job;
            }
            mergeConfigToParameter(contentObject, "writer", writerConfig, etlTable.getId());
            return objectMapper.writeValueAsString(root);
        }
        catch (PluginSecretConflictException ex) {
            throw ex;
        }
        catch (Exception ex) {
            log.warn("Failed to merge writer plugin config, tid={}", etlTable.getId(), ex);
            return job;
        }
    }

    private String resolveEffectiveWriterPassword(VwEtlTableWithSource etlTable)
    {
        if (etlTable == null || etlTable.getTargetId() == null) {
            return null;
        }
        // HDFS writers have no managed writer password slot; only RDBMS/Doris writers carry one.
        if (targetAdapterRegistry.resolve(etlTable).getFamily() == TargetFamily.HDFS) {
            return null;
        }
        EtlTarget target = etlTargetRepo.findById(etlTable.getTargetId()).orElse(null);
        return target == null ? null : credentialCipherService.extractTargetPasswordPlain(target);
    }

    private static String tableLabel(VwEtlTableWithSource etlTable)
    {
        if (etlTable == null) {
            return "";
        }
        return etlTable.getSourceDb() + "." + etlTable.getSourceTable()
            + " -> " + etlTable.getTargetDb() + "." + etlTable.getTargetTable();
    }

    private void mergeConfigToParameter(ObjectNode contentObject, String pluginName, JsonNode customConfig, Long tableId)
    {
        if (customConfig == null || customConfig.isNull()) {
            return;
        }
        if (!customConfig.isObject()) {
            log.warn("Invalid {} plugin config: expected JSON object, tid={}", pluginName, tableId);
            return;
        }

        JsonNode pluginNode = contentObject.get(pluginName);
        if (!(pluginNode instanceof ObjectNode pluginObject)) {
            log.warn("Unexpected job template structure: missing {} object, tid={}", pluginName, tableId);
            return;
        }

        JsonNode parameterNode = pluginObject.get("parameter");
        ObjectNode parameterObject;
        if (parameterNode == null || parameterNode.isNull()) {
            parameterObject = pluginObject.putObject("parameter");
        }
        else if (parameterNode instanceof ObjectNode objectNode) {
            parameterObject = objectNode;
        }
        else {
            log.warn("Unexpected job template structure: {}.parameter is not an object, tid={}", pluginName, tableId);
            return;
        }

        customConfig.properties().forEach(entry -> parameterObject.set(entry.getKey(), entry.getValue()));
    }

    /**
     * Freeze date variables in an already generated job.
     *
     * <p>Used as the dispatch-time guard for templates stored before date freezing existed (or for
     * tables whose refresh failed): a variable left to addax would become a literal and break the
     * run. Jobs generated by the current build contain no placeholders, so this is a no-op.
     *
     * @param job     job JSON about to be executed
     * @param context run date context of the execution
     * @param clock   generation clock used for {@code curr_*} values
     * @param tid     table id, for the warning
     * @return job with every date variable resolved
     */
    public String freezeDateVariables(String job, RunDateContext context, LocalDateTime clock, long tid)
    {
        return substituteDateVariables(job, configService.getDateValues(context, clock), tid);
    }

    /**
     * Substitute every date variable in the final job, including plugin configs merged after the
     * template was rendered.
     *
     * <p>Both {@code biz_*} and {@code curr_*} are frozen here: the job JSON is the record of the
     * dates a run actually uses, so no date variable may survive to addax. {@code biz_*} follows the
     * task's business date; {@code curr_*} is the clock at generation time. Retries reuse the same
     * stored file, which keeps the values reproducible.
     *
     * @param job        final job JSON
     * @param dateValues date variables computed for the target business date
     * @param tid        table id, for the warning
     * @return job with all date variables resolved
     */
    private String substituteDateVariables(String job, Map<String, String> dateValues, long tid)
    {
        if (job == null || job.isEmpty() || dateValues == null || dateValues.isEmpty()) {
            return job;
        }

        String substituted = new StringSubstitutor(dateValues).replace(job);
        Matcher matcher = DATE_VARIABLE_PATTERN.matcher(substituted);
        Set<String> unresolved = new TreeSet<>();
        while (matcher.find()) {
            unresolved.add(matcher.group(1));
        }
        if (!unresolved.isEmpty()) {
            log.warn("Job for tid={} still contains unresolved date variables: {}", tid, unresolved);
        }
        return substituted;
    }

    /**
     * Resolve the engine-agnostic parts of the reader (last business date and target MAX lookup) and
     * let the source adapter render the fragment. The adapter owns the filter syntax and the reader
     * shape; the common layer only knows that a target may have a max value.
     */
    private String buildReaderJob(VwEtlTableWithSource table, Map<String, String> dateValues,
        LocalDate overrideLastEtlDate)
    {
        SourceAdapter adapter = sourceAdapterRegistry.resolve(table);
        TargetAdapter targetAdapter = targetAdapterRegistry.resolve(table);
        List<ColumnMappingService.ResolvedColumnMapping> mappings = columnMappingService.resolve(table.getId());
        String filter = table.getFilter() == null ? "" : table.getFilter();

        LocalDate lastEtlDate = null;
        String partValue = null;
        if (adapter.isIncrementalFilter(filter))
        {
            lastEtlDate = overrideLastEtlDate != null
                ? overrideLastEtlDate
                : statService.getLastEtlDateByTid(table.getId());
            if (lastEtlDate != null)
            {
                // The RDBMS snapshot column holds biz_date_short (yyyyMMdd). A stale HDFS
                // partFormat (or the reverse) must not change how the max lookup scopes that date.
                boolean rdbmsTarget = targetAdapter.getFamily() == TargetFamily.RDBMS;
                String partFormat = rdbmsTarget ? "yyyyMMdd" : table.getPartFormat();
                if (partFormat == null || partFormat.isBlank())
                {
                    partFormat = "yyyyMMdd";
                }
                partValue = lastEtlDate.format(DateTimeFormatter.ofPattern(partFormat));
            }
        }

        // A day-cut/manual refresh template must not silently degrade to "read the whole table" when
        // no incremental position can be established: that turns an incremental table into a full
        // reload and still reports success. First collection never reaches the lookup (no last ETL
        // date), and a fillback may legitimately have no target data for its window, so only the
        // refresh path is strict. A remembered water mark counts as a position even when the
        // partition query returns nothing: the table simply missed a day.
        boolean strictMaxLookup = overrideLastEtlDate == null;
        ReaderJobContext context = new ReaderJobContext(dateValues, lastEtlDate, partValue, mappings,
            (column, part) -> {
                Object maxValue = targetAdapter.getMaxValue(table, column, part);
                if (maxValue == null && strictMaxLookup) {
                    throw new IncrementalPositionUnavailableException(
                        "无法确定目标端增量位点（列 " + column + "，业务日期 " + part
                            + "）：目标端查询无结果，也没有历史水位。已拒绝生成会把整表重读一遍的任务模板，"
                            + "请检查目标表分区/业务日期列绑定或目标端连通性。", null);
                }
                return maxValue;
            });
        ObjectNode reader = adapter.buildReaderJob(table, context);
        if (reader.get("parameter") instanceof ObjectNode parameter)
        {
            JsonNode sanitizedReaderConfig = pluginConfigSecretValidator.reconcileForRender(
                table.getReaderPluginConfig(),
                PluginConfigSecretValidator.READER_ROOT,
                () -> credentialCipherService.decryptSourcePassword(table),
                table.getId(),
                tableLabel(table)
            );
            adapter.mergeReaderPluginConfig(parameter, sanitizedReaderConfig, table, dateValues);
        }
        return reader.toString();
    }

    /**
     * 根据表 ID 删除对应的采集任务
     *
     * @param tableId 表ID
     */
    public void deleteByTid(long tableId)
    {
        jobRepo.deleteById(tableId);
    }

    /**
     * 根据数据源 ID 更新相关的采集任务
     *
     * @param sid 数据源 ID
     */
    // 根据数据源 ID 更新相关的任务
    public void updateJobBySourceId(int sid)
    {
        // One table raising (a missing incremental position now raises) must not stop the rest of the
        // source from being re-templated: the tables after it would keep their old templates while the
        // edit that triggered this refresh is already committed.
        LocalDateTime clock = LocalDateTime.now();
        for (VwEtlTableWithSource table : vwEtlTableWithSourceRepo
            .findBySidAndEnabledTrueAndStatusNotAndRetiredAtIsNull(sid, TableStatus.EXCLUDE_COLLECT))
        {
            try {
                updateJob(table, calendarService.contextForTable(table.getCalendar(),
                    clock.toLocalDate(), clock.toLocalTime()), clock);
            }
            catch (RuntimeException e) {
                log.warn("Failed to regenerate the job template for tid {} after the source {} changed: {}",
                    table.getId(), sid, e.getMessage());
            }
        }
    }

    /**
     * The event is published from an {@code afterCommit} callback, where the request transaction is
     * already committed but still bound to the thread: a write from there is rolled back on cleanup.
     * Running the handler on the async executor gives the refresh its own transaction.
     */
    @Async
    @EventListener
    public void handleSourceUpdatedEvent(SourceUpdatedEvent event)
    {
        if (event.isConnectionChanged()) {
            // A new server can answer the identifier-policy probe differently (mysql
            // lower_case_table_names, sqlserver collation), so the stored route keys follow the edit.
            collectionScopeService.refreshSourceKeys(event.getSourceId());
            updateJobBySourceId(event.getSourceId());
        }
    }

}
