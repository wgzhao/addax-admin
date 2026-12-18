package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.dto.CollectableTableDto;
import com.wgzhao.addax.admin.dto.DbConnectDto;
import com.wgzhao.addax.admin.dto.SourceView;
import com.wgzhao.addax.admin.dto.TableMetaDto;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.common.CalendarType;
import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.security.CredentialCipherService;
import com.wgzhao.addax.admin.service.AuthzService;
import com.wgzhao.addax.admin.service.SourceService;
import com.wgzhao.addax.admin.service.SystemConfigService;
import com.wgzhao.addax.admin.service.TableService;
import com.wgzhao.addax.admin.service.DictService;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.source.SourceAccessException;
import com.wgzhao.addax.admin.service.source.SourceAdapter;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.source.SourceRef;
import com.wgzhao.addax.admin.utils.DbUtil;
import lombok.AllArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;

/**
 * 数据源管理控制器，提供数据源及相关元数据的管理接口
 */
@RestController
@RequestMapping("/sources")
@AllArgsConstructor
public class SourceController
{
    private final SourceService sourceService;
    private final AuthzService authzService;
    private final TableService tableService;
    private final SystemConfigService configService;
    private final AuditRecorder auditRecorder;
    private final CollectionScopeService collectionScopeService;
    private final SourceAdapterRegistry sourceAdapterRegistry;
    private final CredentialCipherService credentialCipherService;

    /**
     * 查询所有数据源
     *
     * @return 数据源列表
     */
    @GetMapping("")
    public ResponseEntity<List<SourceView>> list()
    {
        return ResponseEntity.ok(visibleSources(sourceService.findAll()));
    }

    /**
     * 查询有效的数据源
     *
     * @return 有效的数据源列表
     */
    @GetMapping("/enabled")
    public ResponseEntity<List<SourceView>> listEnabled()
    {
        return ResponseEntity.ok(visibleSources(sourceService.findEnabledSources()));
    }

    private List<SourceView> visibleSources(List<EtlSource> sources)
    {
        Set<Integer> allowed = authzService.readableSourceIds();
        if (allowed != null) {
            sources = sources.stream().filter(source -> allowed.contains(source.getId())).toList();
        }
        return sources.stream()
            .map(source -> SourceView.of(source, authzService.canViewOperationalSource(source.getId())))
            .toList();
    }

    /**
     * 新建数据源
     *
     * @param etlSource 数据源对象（请求体），字段详见 {@link EtlSource}
     * @return 新建的数据源对象（201 Created）
     */
    @PostMapping("")
    @Transactional
    public ResponseEntity<SourceView> createSource(@RequestBody EtlSource etlSource)
    {
        if (etlSource.getId() > 0) {
            throw new ApiException(400, "Source ID must not be provided when creating a new source");
        }
        // 校验采集时间与切日时间的距离，创建时如果不满足规则则直接失败并返回提示
        validateStartAt(etlSource.getStartAt());
        validateInsightConfig(etlSource.getInsightConfig());
        etlSource.setCalendar(normalizeCalendar(etlSource.getCalendar()));
        etlSource.setPass(credentialCipherService.resolvePasswordForSourceCreate(etlSource.getPass()));
        EtlSource saved = sourceService.create(etlSource);
        auditRecorder.success("SOURCE_CREATED", "CONFIG", "WARNING", "ETL_SOURCE",
            saved.getId(), saved.getName(), null, saved);
        return ResponseEntity.status(201).body(SourceView.of(saved, true));
    }

    /**
     * 保存数据源
     *
     * @param id 数据源ID（路径参数）
     * @param etlSource 数据源对象（请求体），字段详见 {@link EtlSource}
     * @return 更新的记录数
     */
    @PutMapping("/{id}")
    @Transactional
    public ResponseEntity<Integer> updateSource(@PathVariable int id, @RequestBody EtlSource etlSource)
    {
        authzService.requireSourceOperate(id);
        if (etlSource.getId() != id) {
            throw new ApiException(400, "ID in path and body do not match");
        }
        EtlSource existing = sourceService.findById(id).orElseThrow(() -> new ApiException(404, "Source not found"));
        java.util.Map<String, Object> before = sourceSnapshot(existing);
        CredentialCipherService.PasswordResolution passwordResolution =
            credentialCipherService.resolvePasswordForSourceUpdate(existing, etlSource);
        etlSource.setPass(passwordResolution.persistedValue());
        // 校验采集时间与切日时间的距离，更新时如果不满足规则则直接失败并返回提示
        validateStartAt(etlSource.getStartAt());
        validateInsightConfig(etlSource.getInsightConfig());
        etlSource.setCalendar(normalizeCalendar(etlSource.getCalendar()));
        // Capture the comparison before save(): findById() and save() share the persistence context,
        // so merge() updates the managed instance `existing` points at and a later comparison would
        // always look unchanged.
        boolean connectionConfigChanged = !java.util.Objects.equals(existing.getUrl(), etlSource.getUrl())
            || !java.util.Objects.equals(existing.getUsername(), etlSource.getUsername())
            || !java.util.Objects.equals(existing.getConnectConfig(), etlSource.getConnectConfig());
        boolean passwordChanged = passwordResolution.passwordChanged();
        sourceService.save(etlSource);
        // Explicit flag: the before/after snapshots redact the password, so a password rotation is
        // otherwise indistinguishable from an unchanged credential in the audit row.
        java.util.Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("connectionChanged", connectionConfigChanged || passwordChanged);
        metadata.put("passwordChanged", passwordChanged);
        auditRecorder.success("SOURCE_UPDATED", "CONFIG", "WARNING", "ETL_SOURCE",
            id, etlSource.getName(), before, sourceSnapshot(etlSource), metadata);

        return ResponseEntity.ok(1);
    }

    private java.util.Map<String, Object> sourceSnapshot(EtlSource source)
    {
        java.util.Map<String, Object> snapshot = new java.util.LinkedHashMap<>();
        snapshot.put("id", source.getId());
        snapshot.put("name", source.getName());
        snapshot.put("url", source.getUrl());
        snapshot.put("username", source.getUsername());
        snapshot.put("pass", source.getPass());
        snapshot.put("startAt", source.getStartAt());
        snapshot.put("calendar", source.getCalendar());
        snapshot.put("prerequisite", source.getPrerequisite());
        snapshot.put("preScript", source.getPreScript());
        snapshot.put("remark", source.getRemark());
        snapshot.put("enabled", source.isEnabled());
        snapshot.put("maxConcurrency", source.getMaxConcurrency());
        snapshot.put("dbType", source.getDbType());
        snapshot.put("connectConfig", source.getConnectConfig());
        return snapshot;
    }

    /**
     * 查询单个数据源
     *
     * @param id 数据源ID（路径参数），示例: 1
     * @return 数据源对象
     */
    @GetMapping("/{id}")
    public ResponseEntity<SourceView> get(
        @PathVariable int id)
    {
        authzService.requireSourceRead(id);
        return sourceService.findById(id)
            .map(source -> ResponseEntity.ok(
                SourceView.of(source, authzService.canViewOperationalSource(id))))
            .orElseThrow(() -> new ApiException(404, "Source not found"));
    }

    /**
     * 删除数据源
     *
     * @param id 数据源ID（路径参数），示例: 1
     * @return 无内容响应（204）或错误（400/404）
     */
    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<Void> delete(
        @PathVariable int id)
    {
        int tableCountBySourceId = tableService.getTableCountBySourceId(id);
        if (tableCountBySourceId > 0) {
            throw new ApiException(400, "Cannot delete source with associated tables");
        }
        EtlSource before = sourceService.getSource(id);
        if (sourceService.existsById(id)) {
            sourceService.deleteById(id);
            auditRecorder.success("SOURCE_DELETED", "CONFIG", "WARNING", "ETL_SOURCE",
                id, before == null ? null : before.getName(), before, null);
            return ResponseEntity.noContent().build();
        }
        else {
            throw new ApiException(404, "Source not found");
        }
    }

    /**
     * 测试数据源连接
     *
     * @param payload 连接参数（请求体），包含 url, username, password；示例: {"url":"jdbc:mysql://localhost:3306/test","username":"root","password":"123456"}
     * @return 是否连接成功
     */
    @PostMapping("/test-connect")
    public ResponseEntity<Boolean> testConnect(@RequestBody DbConnectDto payload)
    {
        if (payload.sourceId() != null) {
            authzService.requireSourceOperate(payload.sourceId());
        }
        else {
            // A source-less test is the add-source form; only admins may create sources.
            authzService.requireAdmin();
        }
        EtlSource existing = null;
        if (payload.sourceId() != null) {
            existing = sourceService.getSource(payload.sourceId());
            if (existing == null) {
                throw new ApiException(404, "Source not found");
            }
        }
        SourceRef incomingRef = new SourceRef(payload.sourceId(), payload.dbType(), payload.url(),
            payload.username(), payload.password(), payload.connectConfig());
        String password = credentialCipherService.resolvePasswordForSourceTestConnect(existing, incomingRef);
        SourceRef ref = new SourceRef(payload.sourceId(), payload.dbType(), payload.url(),
            payload.username(), password, payload.connectConfig());
        SourceAdapter adapter = sourceAdapterRegistry.resolve(ref);
        boolean isConnected = adapter.testConnection(ref);
        java.util.Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("connected", isConnected);
        metadata.put("username", payload.username());
        auditRecorder.success("SOURCE_CONNECTION_TESTED", "CONFIG", "INFO", "ETL_SOURCE",
            payload.sourceId(), payload.url(), null, null,
            metadata);
        return ResponseEntity.ok(isConnected);
    }

    /**
     * 查询采集源下所有数据库
     *
     * @param sourceId 数据源ID（路径参数），示例: 1
     * @return 数据库名称列表
     */
    @GetMapping("/{sourceId}/databases")
    public ResponseEntity<List<String>> listDatabases(
        @PathVariable int sourceId)
    {
        authzService.requireSourceOperate(sourceId);
        EtlSource source = sourceService.getSource(sourceId);
        if (source == null) {
            throw new ApiException(400, "sourceId 对应的采集源不存在");
        }
        try
        {
            return ResponseEntity.ok(sourceAdapterRegistry.resolve(source)
                .listNamespaces(credentialCipherService.toDecryptedSourceRef(source)));
        }
        catch (SourceAccessException e)
        {
            throw new ApiException(500, e.getMessage());
        }
    }

    /**
     * 采集源类型与能力，前端据此渲染类型下拉和按引擎区分的表单/控件。
     */
    @GetMapping("/types")
    public ResponseEntity<List<com.wgzhao.addax.admin.service.source.SourceDescriptor>> types()
    {
        return ResponseEntity.ok(sourceAdapterRegistry.descriptors());
    }

    /**
     * 查询指定采集路由下可新增的表（含表注释）。
     *
     * <p>目标端与目标库属于采集身份的一部分：同一张源表在 A 目标库采集后，仍应出现在 B 目标库
     * 的可新增列表中。已退役的定义不提供“新建”，而是返回 RETIRED 状态供前端恢复。</p>
     *
     * @param sourceId 数据源ID（路径参数）
     * @param dbName 源数据库名（路径参数）
     * @param targetId 目标端ID（查询参数）
     * @param targetDb 目标库名（查询参数，可选；不传时只按目标端过滤）
     * @return 可新增/可恢复的源表列表
     */
    @GetMapping("/{sourceId}/databases/{dbName}/tables/collectable")
    public ResponseEntity<List<CollectableTableDto>> listCollectableTables(
        @PathVariable int sourceId,
        @PathVariable String dbName,
        @RequestParam Long targetId,
        @RequestParam(required = false) String targetDb)
    {
        authzService.requireSourceOperate(sourceId);
        EtlSource source = sourceService.getSource(sourceId);
        if (source == null) {
            throw new ApiException(400, "sourceId 对应的采集源不存在");
        }
        return ResponseEntity.ok(collectionScopeService.collectable(source, dbName, targetId, targetDb));
    }

    /**
     * 查询采集源在指定目标端上最近使用的目标库，供批量新增向导作为建议值。
     * 目标库仍然是用户显式输入的路由字段，不会从采集源编号推导。
     *
     * @param sourceId 采集源 ID（路径参数）
     * @param targetId 目标端 ID（查询参数）
     * @return 按最近使用时间倒序排列的目标库名
     */
    @GetMapping("/{sourceId}/target-databases")
    public ResponseEntity<List<String>> listRecentTargetDatabases(
        @PathVariable int sourceId,
        @RequestParam Long targetId)
    {
        authzService.requireSourceOperate(sourceId);
        if (sourceService.getSource(sourceId) == null) {
            throw new ApiException(400, "sourceId 对应的采集源不存在");
        }
        return ResponseEntity.ok(tableService.findRecentTargetDbs(sourceId, targetId));
    }

    /**
     * 查询未采集的表(含表注释)
     *
     * @param sourceId 数据源ID（路径参数），示例: 1
     * @param dbName 数据库名（路径参数），示例: db
     * @return 表元数据列表
     */
    @GetMapping("/{sourceId}/databases/{dbName}/tables/uncollected")
    public ResponseEntity<List<TableMetaDto>> listUncollectedTables(
        @PathVariable int sourceId,
        @PathVariable String dbName)
    {
        authzService.requireSourceOperate(sourceId);
        List<TableMetaDto> result;
        List<String> existsTables = tableService.getTablesBySidAndDb(sourceId, dbName);
        // 为了尽量避免大小写带来的不一致，这里做一个双写的Set
        Set<String> existsSet = new HashSet<>();
        for (String t : existsTables) {
            existsSet.add(t);
            existsSet.add(t.toLowerCase());
        }
        EtlSource source = sourceService.getSource(sourceId);
        if (source == null) {
            throw new ApiException(400, "sourceId 对应的采集源不存在");
        }

        result = sourceService.getUncollectedTables(source, dbName, existsSet);
        if (result == null) {
            throw new ApiException(500, "获取未采集表失败");
        }
        return ResponseEntity.ok(result);
    }

    // 验证采集时间与系统配置的切日时间间隔是否过近（最小间隔 10 分钟）
    /**
     * Insight thresholds are free-form JSON on the entity, so validate the four numbers the
     * report will read. Unknown keys are ignored; malformed numbers must not reach SQL casts.
     */
    private void validateInsightConfig(tools.jackson.databind.JsonNode config)
    {
        if (config == null || config.isNull()) {
            return;
        }
        if (!config.isObject()) {
            throw new ApiException(400, "数据质量阈值必须是一个 JSON 对象");
        }
        for (String key : List.of("lowRate", "highRate", "timeRate")) {
            tools.jackson.databind.JsonNode value = config.get(key);
            if (value != null && (!value.isNumber() || value.asDouble() < 0)) {
                throw new ApiException(400, key + " 必须是不小于 0 的数字");
            }
        }
        tools.jackson.databind.JsonNode minDays = config.get("minDays");
        if (minDays != null && (!minDays.isNumber() || minDays.asInt() < 1)) {
            throw new ApiException(400, "minDays 必须是不小于 1 的整数");
        }
    }

    private void validateStartAt(LocalTime startAt)
    {
        if (startAt == null) {
            return;
        }
        LocalTime switchTime = configService.getSwitchTimeAsTime();
        long diffMinutes = Math.abs(ChronoUnit.MINUTES.between(startAt, switchTime));
        long minDiff = Math.min(diffMinutes, 24 * 60 - diffMinutes);
        if (minDiff < 10) {
            throw new ApiException(400, "采集时间与切日时间(" + switchTime + ")过于接近（" + minDiff + " 分钟）。请确保至少相差 10 分钟以上，推荐前后间隔为 30 分钟。");
        }
    }

    /**
     * 校验并归一化采集日历：空值表示自然日（统一存 null），未知取值直接拒绝。写错的日历名若静默退化成
     * 自然日，就会在休息日照常采集，恰好是这个功能要避免的结果。
     */
    private String normalizeCalendar(String calendar)
    {
        CalendarType parsed = CalendarType.parse(calendar)
            .orElseThrow(() -> new ApiException(400, "未知的采集日历：" + calendar
                + "，可选值：" + Arrays.toString(CalendarType.values())));
        return parsed == CalendarType.NATURAL_DAY ? null : parsed.name();
    }
}
