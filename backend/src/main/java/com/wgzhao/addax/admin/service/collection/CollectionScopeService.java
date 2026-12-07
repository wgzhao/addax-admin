package com.wgzhao.addax.admin.service.collection;

import com.wgzhao.addax.admin.dto.CollectableTableDto;
import com.wgzhao.addax.admin.dto.TableMetaDto;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.repository.EtlSourceRepo;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import com.wgzhao.addax.admin.service.source.SourceAccessException;
import com.wgzhao.addax.admin.service.source.SourceAdapter;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.source.SourceRef;
import com.wgzhao.addax.admin.utils.DbUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Defines what "already collected" means and keeps the add-table/create/restore checks on the same
 * route identity.
 *
 * <p>A collection route is {@code (sid, source db, source table, target id, target db)}. Source and
 * target names are compared with the dialect policy, not with a case-blind guess. A route has one
 * {@code etl_table} row for its whole lifecycle: retirement is a state, and re-collecting restores
 * that row rather than inserting a second one.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CollectionScopeService
{
    private static final long POLICY_TTL_MS = 60_000;

    /**
     * Separator for the stored route keys. A unit separator cannot appear in a real database or
     * table name, so two key fragments can never collide by shifting a character across the
     * boundary. NUL would be the obvious choice but PostgreSQL text cannot store it.
     */
    private static final char KEY_SEPARATOR = '\u001f';

    private final EtlTableRepo tableRepo;
    private final EtlSourceRepo sourceRepo;
    private final EtlTargetRepo targetRepo;
    private final SourceAdapterRegistry sourceAdapterRegistry;
    private final Map<String, CachedPolicy> policyCache = new ConcurrentHashMap<>();

    private record CachedPolicy(IdentifierPolicy policy, long expiresAt)
    {
    }

    /**
     * Route rows of the sources a batch touches, loaded in one projection query. A batch create of
     * hundreds of tables used to re-read the whole source (formula columns included) once per
     * table; the snapshot keeps the same live-key comparison with a single query per source.
     */
    public static final class RouteSnapshot
    {
        private final Map<Integer, List<RouteEntry>> rowsBySid;

        private RouteSnapshot(Map<Integer, List<RouteEntry>> rowsBySid)
        {
            this.rowsBySid = rowsBySid;
        }

        private List<RouteEntry> rows(Integer sid)
        {
            return rowsBySid.getOrDefault(sid, List.of());
        }

        /** Include a row this batch just saved so later items see the route as occupied. */
        public void add(EtlTable table)
        {
            if (table == null || table.getSid() == null)
            {
                return;
            }
            rowsBySid.computeIfAbsent(table.getSid(), k -> new ArrayList<>()).add(RouteEntry.of(table));
        }
    }

    private record RouteEntry(Long id, Integer sid, String sourceDb, String sourceTable,
        String targetDb, String targetTable, Long targetId, LocalDateTime retiredAt, String retiredBy)
    {
        static RouteEntry of(EtlTableRepo.RouteRow row)
        {
            return new RouteEntry(row.getId(), row.getSid(), row.getSourceDb(), row.getSourceTable(),
                row.getTargetDb(), row.getTargetTable(), row.getTargetId(), row.getRetiredAt(),
                row.getRetiredBy());
        }

        static RouteEntry of(EtlTable table)
        {
            return new RouteEntry(table.getId(), table.getSid(), table.getSourceDb(),
                table.getSourceTable(), table.getTargetDb(), table.getTargetTable(), table.getTargetId(),
                table.getRetiredAt(), table.getRetiredBy());
        }
    }

    public record Definition(
        Long id,
        Integer sid,
        String sourceDb,
        String sourceTable,
        String targetDb,
        String targetTable,
        Long targetId,
        LocalDateTime retiredAt,
        String retiredBy)
    {
        public boolean active()
        {
            return retiredAt == null;
        }
    }

    /**
     * Source tables the selected route may still take. Active definitions are omitted; retired ones are
     * returned with their definition id so the UI can restore instead of creating a duplicate.
     */
    public List<CollectableTableDto> collectable(EtlSource source, String dbName, Long targetId, String targetDb)
    {
        EtlTarget target = resolveTarget(targetId, true);
        IdentifierPolicy targetPolicy = IdentifierPolicy.forTarget(target);
        String targetDbKey = isBlank(targetDb) ? null : targetPolicy.key(targetDb.trim());
        try
        {
            SourceAdapter adapter = sourceAdapterRegistry.resolve(source);
            SourceRef ref = SourceRef.of(source);
            IdentifierPolicy sourcePolicy = adapter.identifierPolicy(ref, dbName);
            Map<String, Definition> definitions = definitions(
                source.getId(), target.getId(), targetDbKey, sourcePolicy, targetPolicy);
            List<TableMetaDto> all = adapter.listTables(ref, dbName);
            List<CollectableTableDto> result = new ArrayList<>(all.size());
            for (TableMetaDto meta : all)
            {
                Definition definition = definitions.get(sourceKey(sourcePolicy, dbName, meta.name()));
                if (definition == null)
                {
                    result.add(new CollectableTableDto(meta.name(), meta.comment(), meta.approxRowCount(),
                        "AVAILABLE", null, null, null));
                }
                else if (!definition.active())
                {
                    result.add(new CollectableTableDto(meta.name(), meta.comment(), meta.approxRowCount(),
                        "RETIRED", definition.id(), definition.retiredAt(), definition.retiredBy()));
                }
                // An active definition is already collected for this route and must not be offered as new.
            }
            return result;
        }
        catch (SourceAccessException e)
        {
            log.warn("Failed to list collectable tables for source {}: {}", source.getId(), e.getMessage());
            throw new ApiException(500, "获取可采集表失败: " + e.getMessage());
        }
    }

    /**
     * Preload the route rows of the given sources for a batch of create checks.
     */
    public RouteSnapshot snapshotRoutes(Collection<Integer> sids)
    {
        Map<Integer, List<RouteEntry>> rows = new HashMap<>();
        List<Integer> ids = sids == null ? List.of()
            : sids.stream().filter(Objects::nonNull).distinct().toList();
        if (!ids.isEmpty())
        {
            for (EtlTableRepo.RouteRow row : tableRepo.findRouteRowsBySids(ids))
            {
                rows.computeIfAbsent(row.getSid(), k -> new ArrayList<>()).add(RouteEntry.of(row));
            }
        }
        return new RouteSnapshot(rows);
    }

    /**
     * Reject a create that would duplicate an existing route. The retired case is deliberately a
     * different error: the caller must restore the existing definition, not insert another row.
     */
    public void assertCreatable(EtlTable table)
    {
        assertCreatable(table, snapshotRoutes(table == null || table.getSid() == null
            ? List.of() : List.of(table.getSid())));
    }

    public void assertCreatable(EtlTable table, RouteSnapshot snapshot)
    {
        validateCreatePayload(table);
        table.setTargetDb(table.getTargetDb().trim());
        table.setTargetTable(table.getTargetTable().trim());
        EtlTarget target = resolveTarget(table.getTargetId(), true);
        table.setTargetId(target.getId());
        EtlSource source = sourceRepo.findById(table.getSid())
            .orElseThrow(() -> new ApiException(400, "采集源不存在: " + table.getSid()));

        IdentifierPolicy sourcePolicy = sourcePolicy(source, table.getSourceDb());
        IdentifierPolicy targetPolicy = IdentifierPolicy.forTarget(target);
        Long defaultTargetId = defaultTargetId();
        String sourceKey = sourceKey(sourcePolicy, table.getSourceDb(), table.getSourceTable());
        String targetDbKey = targetPolicy.key(table.getTargetDb().trim());
        String targetTableKey = targetPolicy.key(table.getTargetTable().trim());
        setRouteKeys(table, sourcePolicy, targetPolicy);

        for (RouteEntry row : snapshot.rows(table.getSid()))
        {
            if (!belongsToTarget(row.targetId(), target.getId(), defaultTargetId))
            {
                continue;
            }
            if (!targetDbKey.equals(targetPolicy.key(row.targetDb())))
            {
                continue;
            }
            if (sourceKey.equals(sourceKey(sourcePolicy, row.sourceDb(), row.sourceTable())))
            {
                throw duplicateSourceException(target, row);
            }
            // Two different source tables may not own the same physical target table, even across
            // batches. Retired rows do not reserve the target table; the preview still reports it.
            if (row.retiredAt() == null
                && targetTableKey.equals(targetPolicy.key(row.targetTable())))
            {
                throw new ApiException(409, "目标表已被其他采集定义占用: "
                    + row.targetDb() + "." + row.targetTable()
                    + "（采集表 ID " + row.id() + "）");
            }
        }
    }

    /**
     * A retired definition may only be restored when no other active row occupies its route or target
     * table. Other retired rows are historical duplicates and are left for the audit.
     */
    public void assertRestorable(EtlTable table)
    {
        EtlTarget target = resolveTarget(table.getTargetId(), false);
        table.setTargetId(target.getId());
        EtlSource source = sourceRepo.findById(table.getSid())
            .orElseThrow(() -> new ApiException(400, "采集源不存在: " + table.getSid()));

        IdentifierPolicy sourcePolicy = sourcePolicy(source, table.getSourceDb());
        IdentifierPolicy targetPolicy = IdentifierPolicy.forTarget(target);
        Long defaultTargetId = defaultTargetId();
        String sourceKey = sourceKey(sourcePolicy, table.getSourceDb(), table.getSourceTable());
        String targetDbKey = targetPolicy.key(table.getTargetDb());
        String targetTableKey = targetPolicy.key(table.getTargetTable());
        setRouteKeys(table, sourcePolicy, targetPolicy);

        for (RouteEntry row : snapshotRoutes(List.of(table.getSid())).rows(table.getSid()))
        {
            if (Objects.equals(row.id(), table.getId())
                || !belongsToTarget(row.targetId(), target.getId(), defaultTargetId)
                || row.retiredAt() != null
                || !targetDbKey.equals(targetPolicy.key(row.targetDb())))
            {
                continue;
            }
            if (sourceKey.equals(sourceKey(sourcePolicy, row.sourceDb(), row.sourceTable()))
                || targetTableKey.equals(targetPolicy.key(row.targetTable())))
            {
                throw new ApiException(409, "该采集路由已有活动定义（采集表 ID " + row.id()
                    + "），不能恢复退役表");
            }
        }
    }

    /**
     * An edit may move a definition onto a route that is already occupied. Retired rows count as
     * occupancy too, because the route is supposed to have exactly one row across its lifecycle.
     */
    public void assertRouteUnique(EtlTable table, Long excludeId)
    {
        requireText(table.getSourceDb(), "sourceDb");
        requireText(table.getSourceTable(), "sourceTable");
        requireText(table.getTargetDb(), "targetDb");
        requireText(table.getTargetTable(), "targetTable");
        table.setTargetDb(table.getTargetDb().trim());
        table.setTargetTable(table.getTargetTable().trim());
        EtlTarget target = resolveTarget(table.getTargetId(), false);
        if (table.getTargetId() == null)
        {
            table.setTargetId(target.getId());
        }
        EtlSource source = sourceRepo.findById(table.getSid())
            .orElseThrow(() -> new ApiException(400, "采集源不存在: " + table.getSid()));

        IdentifierPolicy sourcePolicy = sourcePolicy(source, table.getSourceDb());
        IdentifierPolicy targetPolicy = IdentifierPolicy.forTarget(target);
        Long defaultTargetId = defaultTargetId();
        String sourceKey = sourceKey(sourcePolicy, table.getSourceDb(), table.getSourceTable());
        String targetDbKey = targetPolicy.key(table.getTargetDb());
        String targetTableKey = targetPolicy.key(table.getTargetTable());
        setRouteKeys(table, sourcePolicy, targetPolicy);

        for (RouteEntry row : snapshotRoutes(List.of(table.getSid())).rows(table.getSid()))
        {
            if (Objects.equals(row.id(), excludeId)
                || !belongsToTarget(row.targetId(), target.getId(), defaultTargetId)
                || !targetDbKey.equals(targetPolicy.key(row.targetDb())))
            {
                continue;
            }
            if (sourceKey.equals(sourceKey(sourcePolicy, row.sourceDb(), row.sourceTable())))
            {
                throw duplicateSourceException(target, row);
            }
            if (row.retiredAt() == null
                && targetTableKey.equals(targetPolicy.key(row.targetTable())))
            {
                throw new ApiException(409, "目标表已被其他采集定义占用: "
                    + row.targetDb() + "." + row.targetTable()
                    + "（采集表 ID " + row.id() + "）");
            }
        }
    }

    /**
     * Look up the route before create so the preview can surface a precise finding instead of letting
     * the commit fail later.
     */
    public Definition findDefinition(Integer sid, String sourceDb, String sourceTable,
        Long targetId, String targetDb)
    {
        if (sid == null || isBlank(sourceDb) || isBlank(sourceTable) || targetId == null
            || isBlank(targetDb))
        {
            return null;
        }
        EtlSource source = sourceRepo.findById(sid).orElse(null);
        EtlTarget target = targetRepo.findById(targetId).orElse(null);
        if (source == null || target == null)
        {
            return null;
        }
        IdentifierPolicy sourcePolicy = sourcePolicy(source, sourceDb);
        IdentifierPolicy targetPolicy = IdentifierPolicy.forTarget(target);
        String sourceKey = sourceKey(sourcePolicy, sourceDb, sourceTable);
        String targetDbKey = targetPolicy.key(targetDb.trim());
        Long defaultTargetId = defaultTargetId();
        Definition found = null;
        for (RouteEntry row : snapshotRoutes(List.of(sid)).rows(sid))
        {
            if (!belongsToTarget(row.targetId(), targetId, defaultTargetId)
                || !targetDbKey.equals(targetPolicy.key(row.targetDb()))
                || !sourceKey.equals(sourceKey(sourcePolicy, row.sourceDb(), row.sourceTable())))
            {
                continue;
            }
            Definition candidate = toDefinition(row);
            found = found == null ? candidate : prefer(found, candidate);
        }
        return found;
    }

    /**
     * Target identity used by the batch commit's in-batch duplicate check. Hive folds to lower case;
     * an RDBMS target is compared exactly.
     */
    public String targetKey(EtlTable table)
    {
        EtlTarget target = resolveTarget(table.getTargetId(), false);
        IdentifierPolicy policy = IdentifierPolicy.forTarget(target);
        return target.getId() + "\u0000" + policy.key(trim(table.getTargetDb()))
            + "\u0000" + policy.key(trim(table.getTargetTable()));
    }

    /**
     * Recompute the stored route keys for an edit that did not change the route. The client sends the
     * whole table entity, so without this the internal key columns would be written back as null and
     * the partial unique indexes would stop seeing the row.
     */
    public void applyRouteKeys(EtlTable table)
    {
        EtlTarget target = resolveTarget(table.getTargetId(), false);
        table.setTargetId(target.getId());
        EtlSource source = sourceRepo.findById(table.getSid())
            .orElseThrow(() -> new ApiException(400, "采集源不存在: " + table.getSid()));
        setRouteKeys(table, sourcePolicy(source, table.getSourceDb()), IdentifierPolicy.forTarget(target));
    }

    private void setRouteKeys(EtlTable table, IdentifierPolicy sourcePolicy, IdentifierPolicy targetPolicy)
    {
        RouteKeys keys = routeKeys(table, sourcePolicy, targetPolicy);
        table.setSourceRouteKey(keys.sourceRouteKey());
        table.setTargetSlotKey(keys.targetSlotKey());
    }

    private record RouteKeys(String sourceRouteKey, String targetSlotKey)
    {
    }

    private RouteKeys routeKeys(EtlTable table, IdentifierPolicy sourcePolicy, IdentifierPolicy targetPolicy)
    {
        String targetDbKey = targetPolicy.key(trim(table.getTargetDb()));
        String sourceRouteKey = targetDbKey + KEY_SEPARATOR
            + sourcePolicy.key(table.getSourceDb()) + KEY_SEPARATOR + sourcePolicy.key(table.getSourceTable());
        String targetSlotKey = targetDbKey + KEY_SEPARATOR + targetPolicy.key(trim(table.getTargetTable()));
        return new RouteKeys(sourceRouteKey, targetSlotKey);
    }

    /**
     * Rewrite the stored keys after the target's identifier policy changed (target type or writer
     * template). Called inside the target update transaction, so a conflict rolls the change back
     * instead of leaving rows whose keys disagree with the policy used to compare them.
     */
    public void refreshTargetKeys(long targetId)
    {
        EtlTarget target = targetRepo.findById(targetId)
            .orElseThrow(() -> new ApiException(404, "目标端不存在: " + targetId));
        IdentifierPolicy targetPolicy = IdentifierPolicy.forTarget(target);
        for (EtlTable row : tableRepo.findByTargetId(targetId))
        {
            EtlSource source = sourceRepo.findById(row.getSid()).orElse(null);
            if (source == null)
            {
                continue;
            }
            RouteKeys keys = routeKeys(row, sourcePolicy(source, row.getSourceDb()), targetPolicy);
            try
            {
                tableRepo.updateRouteKeys(row.getId(), keys.sourceRouteKey(), keys.targetSlotKey());
            }
            catch (DataIntegrityViolationException e)
            {
                throw new ApiException(409, "目标端类型变更会使采集路由冲突（采集表 ID "
                    + row.getId() + "），请先调整采集表");
            }
        }
    }

    /**
     * Drop the cached identifier policies of a source. The cache key is the source id, URL and
     * database name; an edit that leaves the URL unchanged can still point at a server whose case
     * rule or collation differs, and that answer must not be reused.
     */
    public void invalidateSourcePolicy(int sid)
    {
        String prefix = sid + "\u0000";
        if (policyCache.keySet().removeIf(key -> key.startsWith(prefix)))
        {
            log.info("Invalidated identifier policy cache for source {}", sid);
        }
    }

    /**
     * Recompute keys after a source connection change, because the live identifier policy (mysql
     * {@code lower_case_table_names}, sqlserver collation) can change with the server. Runs on the
     * async refresh thread; a row whose new key conflicts keeps its previous key and is logged.
     */
    public void refreshSourceKeys(int sid)
    {
        EtlSource source = sourceRepo.findById(sid).orElse(null);
        if (source == null)
        {
            return;
        }
        invalidateSourcePolicy(sid);
        for (EtlTable row : tableRepo.findBySid(sid))
        {
            if (row.getRetiredAt() != null)
            {
                continue;
            }
            try
            {
                EtlTarget target = resolveTarget(row.getTargetId(), false);
                RouteKeys keys = routeKeys(row, sourcePolicy(source, row.getSourceDb()),
                    IdentifierPolicy.forTarget(target));
                tableRepo.updateRouteKeys(row.getId(), keys.sourceRouteKey(), keys.targetSlotKey());
            }
            catch (DataIntegrityViolationException e)
            {
                log.error("Route key refresh for table {} conflicts with another definition; keeping the previous key",
                    row.getId());
            }
            catch (RuntimeException e)
            {
                log.warn("Failed to refresh the route key for table {}: {}", row.getId(), e.getMessage());
            }
        }
    }

    public EtlTarget resolveTarget(Long targetId, boolean requireEnabled)
    {
        EtlTarget target;
        if (targetId == null)
        {
            target = defaultTarget();
        }
        else
        {
            target = targetRepo.findById(targetId)
                .orElseThrow(() -> new ApiException(404, "目标端不存在: " + targetId));
        }
        if (target == null)
        {
            throw new ApiException(400, "未配置默认目标端，请先创建并启用一个目标端");
        }
        if (requireEnabled && !Boolean.TRUE.equals(target.getEnabled()))
        {
            throw new ApiException(400, "目标端已禁用: " + target.getId());
        }
        return target;
    }

    private EtlTarget defaultTarget()
    {
        return targetRepo.findFirstByIsDefaultTrueOrderByIdAsc()
            .orElseGet(() -> targetRepo.findByEnabledTrueOrderByIsDefaultDescIdAsc().stream()
                .findFirst().orElse(null));
    }

    private Long defaultTargetId()
    {
        EtlTarget target = defaultTarget();
        return target == null ? null : target.getId();
    }

    private IdentifierPolicy sourcePolicy(EtlSource source, String dbName)
    {
        // A batch create/preview validates many tables against one source. Probing the server for every
        // row would open a connection per table; the policy changes only with server configuration.
        String cacheKey = source.getId() + "\u0000" + source.getUrl() + "\u0000" + dbName;
        long now = System.currentTimeMillis();
        CachedPolicy cached = policyCache.get(cacheKey);
        if (cached != null && cached.expiresAt() > now)
        {
            return cached.policy();
        }
        IdentifierPolicy policy;
        try
        {
            policy = sourceAdapterRegistry.resolve(source)
                .identifierPolicy(SourceRef.of(source), dbName);
        }
        catch (RuntimeException e)
        {
            log.warn("Failed to resolve identifier policy for source {}: {}", source.getId(), e.getMessage());
            policy = IdentifierPolicy.EXACT;
        }
        policyCache.put(cacheKey, new CachedPolicy(policy, now + POLICY_TTL_MS));
        return policy;
    }

    private Map<String, Definition> definitions(int sid, long targetId, String targetDbKey,
        IdentifierPolicy sourcePolicy, IdentifierPolicy targetPolicy)
    {
        Long defaultTargetId = defaultTargetId();
        Map<String, Definition> result = new HashMap<>();
        for (RouteEntry row : snapshotRoutes(List.of(sid)).rows(sid))
        {
            if (!belongsToTarget(row.targetId(), targetId, defaultTargetId)
                || (targetDbKey != null && !targetDbKey.equals(targetPolicy.key(row.targetDb()))))
            {
                continue;
            }
            result.merge(sourceKey(sourcePolicy, row.sourceDb(), row.sourceTable()),
                toDefinition(row), CollectionScopeService::prefer);
        }
        return result;
    }

    private static Definition prefer(Definition left, Definition right)
    {
        if (left.active() != right.active())
        {
            return left.active() ? left : right;
        }
        if (left.active())
        {
            return Long.compare(left.id(), right.id()) <= 0 ? left : right;
        }
        if (left.retiredAt() == null)
        {
            return right;
        }
        if (right.retiredAt() == null)
        {
            return left;
        }
        int byRetiredAt = left.retiredAt().compareTo(right.retiredAt());
        if (byRetiredAt != 0)
        {
            return byRetiredAt > 0 ? left : right;
        }
        return Long.compare(left.id(), right.id()) <= 0 ? left : right;
    }

    private static Definition toDefinition(RouteEntry row)
    {
        return new Definition(row.id(), row.sid(), row.sourceDb(), row.sourceTable(),
            row.targetDb(), row.targetTable(), row.targetId(), row.retiredAt(), row.retiredBy());
    }

    private static boolean belongsToTarget(Long rowTargetId, long targetId, Long defaultTargetId)
    {
        Long effective = rowTargetId == null ? defaultTargetId : rowTargetId;
        return effective != null && effective.longValue() == targetId;
    }

    private static String sourceKey(IdentifierPolicy policy, String db, String table)
    {
        return policy.key(db) + "\u0000" + policy.key(table);
    }

    private static void validateCreatePayload(EtlTable table)
    {
        if (table == null)
        {
            throw new ApiException(400, "采集表不能为空");
        }
        if (table.getId() != null && table.getId() > 0)
        {
            throw new ApiException(400, "已存在的采集表不能通过创建接口保存");
        }
        if (table.getId() != null && table.getId() == 0)
        {
            table.setId(null);
        }
        if (table.getSid() == null)
        {
            throw new ApiException(400, "sid 不能为空");
        }
        requireText(table.getSourceDb(), "sourceDb");
        requireText(table.getSourceTable(), "sourceTable");
        requireText(table.getTargetDb(), "targetDb");
        requireText(table.getTargetTable(), "targetTable");
    }

    private static void requireText(String value, String field)
    {
        if (value == null || value.isBlank())
        {
            throw new ApiException(400, field + " 不能为空");
        }
    }

    private static boolean isBlank(String value)
    {
        return value == null || value.isBlank();
    }

    private static String trim(String value)
    {
        return value == null ? "" : value.trim();
    }

    private ApiException duplicateSourceException(EtlTarget target, RouteEntry existing)
    {
        String route = target.getName() + " / " + existing.targetDb();
        if (existing.retiredAt() == null)
        {
            return new ApiException(409, "该源表已在目标端 " + route + " 采集（采集表 ID "
                + existing.id() + "），不能重复创建");
        }
        return new ApiException(409, "该源表在目标端 " + route + " 存在已退役定义（采集表 ID "
            + existing.id() + "），请先恢复；系统不会为同一采集路由新建第二条定义");
    }
}
