package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.DbType;
import com.wgzhao.addax.admin.dto.TableMetaDto;
import com.wgzhao.addax.admin.event.SourceUpdatedEvent;
import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.repository.EtlSourceRepo;
import com.wgzhao.addax.admin.scheduler.CollectionScheduler;
import com.wgzhao.addax.admin.security.CredentialCipherService;
import com.wgzhao.addax.admin.security.EncryptionStatusInvalidatedEvent;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.source.SourceAccessException;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.source.SourceRef;
import com.wgzhao.addax.admin.utils.DbUtil;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;


/**
 * 数据源服务类，负责数据源的增删改查及相关元数据操作。
 */
@Service
@AllArgsConstructor
@Slf4j
public class SourceService
{
    private static final String REDIS_SOURCE_UPDATE_CHANNEL = "etl:source:updated";

    /**
     * 数据源仓库
     */
    private final EtlSourceRepo etlSourceRepo;
    /**
     * 采集任务调度服务
     */
    private final CollectionScheduler collectionScheduler;

    private final ApplicationEventPublisher eventPublisher;

    // Redis template used to broadcast source updates across cluster nodes
    private final StringRedisTemplate redisTemplate;

    private final SourceAdapterRegistry sourceAdapterRegistry;

    private final CollectionScopeService collectionScopeService;

    private final CredentialCipherService credentialCipherService;

    /**
     * 根据ID获取数据源对象
     *
     * @param sid 数据源ID
     * @return 数据源对象或null
     */
    public EtlSource getSource(Integer sid)
    {
        return etlSourceRepo.findById(sid).orElse(null);
    }

    /**
     * 查询所有数据源
     *
     * @return 数据源列表
     */
    public List<EtlSource> findAll()
    {
        return etlSourceRepo.findAll();
    }

    /**
     * 根据ID查询数据源
     *
     * @param id 数据源ID
     * @return 可选数据源对象
     */
    public Optional<EtlSource> findById(int id)
    {
        return etlSourceRepo.findById(id);
    }

    /**
     * 保存数据源对象，并根据需要更新调度任务
     *
     * @param etlSource 数据源对象
     * @return 保存后的数据源对象
     */
    public EtlSource save(EtlSource etlSource)
    {
        // 需要和现有数据的调度时间进行对比，如果不相同，则还需要更新调度时间
        EtlSource existing = etlSourceRepo.findById(etlSource.getId()).orElse(null);

        sourceAdapterRegistry.resolveForSave(etlSource, existing);
        if (existing == null) {
            etlSourceRepo.save(etlSource);
            eventPublisher.publishEvent(new EncryptionStatusInvalidatedEvent("source_saved"));
            return etlSource;
        }

        // Capture the comparison before save(). findById() and save() share the persistence context
        // inside the controller transaction, so merge() updates the same managed instance `existing`
        // points at; comparing afterwards would always see the new values and silently skip both the
        // job-template refresh and the schedule broadcast.
        boolean scheduleChanged = !Objects.equals(existing.getStartAt(), etlSource.getStartAt());
        boolean calendarChanged = !Objects.equals(existing.getCalendar(), etlSource.getCalendar());

        // Compare the connection fields individually: concatenating them lets a value boundary shift
        // hide a real change (url "ab" + user "c" equals url "a" + user "bc"), which would skip the
        // job-template refresh. Password changes no longer need template re-rendering because
        // persisted templates store placeholders, but comparing semantically keeps audit/event behavior clean.
        boolean passwordChanged = !Objects.equals(existing.getPass(), etlSource.getPass());
        if (passwordChanged && existing.getPass() != null && etlSource.getPass() != null) {
            try {
                passwordChanged = !Objects.equals(
                    credentialCipherService.decryptSourcePassword(existing),
                    credentialCipherService.decryptSourcePassword(etlSource));
            }
            catch (RuntimeException ignored) {
                // Treat an unreadable previous ciphertext being overwritten as a password change.
            }
        }
        boolean connectionChanged = !Objects.equals(existing.getUrl(), etlSource.getUrl())
            || !Objects.equals(existing.getUsername(), etlSource.getUsername())
            || passwordChanged
            // Structured connection options live in connect_config for non-JDBC engines; a change there
            // must refresh job templates even when the display URL is unchanged.
            || !Objects.equals(existing.getConnectConfig(), etlSource.getConnectConfig());

        etlSourceRepo.save(etlSource);
        eventPublisher.publishEvent(new EncryptionStatusInvalidatedEvent("source_updated"));

        // 连接源的修改，仅需要一个节点去更新任务模板即可，其他节点通过 Redis 消息通知来更新
        if (connectionChanged) {
            // The live case rule can follow the connection (mysql lower_case_table_names, sqlserver
            // collation). Drop the cached policy now so requests after this save already see the new
            // answer; the async refresh below probes again for the stored keys.
            collectionScopeService.invalidateSourcePolicy(etlSource.getId());
            SourceUpdatedEvent sourceUpdatedEvent = new SourceUpdatedEvent(this, etlSource.getId(), true);
            runAfterCommit(() -> {
                try {
                    eventPublisher.publishEvent(sourceUpdatedEvent);
                }
                catch (Exception e) {
                    // The update is already committed; a failed job-template refresh must not turn the
                    // successful save into a 500. The next table refresh or source save retries it.
                    log.warn("Failed to refresh job templates for sourceId={}: {}", etlSource.getId(),
                        e.getMessage());
                }
            });
        }

        // 如果调度时间或采集日历发生变更，则广播到集群中的其他节点，通知它们重新注册定时任务。
        // The subscriber reads the source in a different transaction, so the message must leave only
        // after this transaction commits; otherwise it can re-register the old schedule.
        if (scheduleChanged || calendarChanged) {
            runAfterCommit(() -> publishScheduleChange(etlSource.getId()));
        }

        return etlSource;
    }

    private void runAfterCommit(Runnable action)
    {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization()
            {
                @Override
                public void afterCommit()
                {
                    action.run();
                }
            });
            return;
        }
        action.run();
    }

    private void publishScheduleChange(int sourceId)
    {
        try {
            redisTemplate.convertAndSend(REDIS_SOURCE_UPDATE_CHANNEL, String.valueOf(sourceId));
            log.info("Published source schedule change for sourceId={} to redis channel {}", sourceId,
                REDIS_SOURCE_UPDATE_CHANNEL);
        }
        catch (Exception e) {
            log.warn("Failed to publish source schedule change for sourceId={} to channel {}: {}",
                sourceId, REDIS_SOURCE_UPDATE_CHANNEL, e.getMessage());
        }
    }

    /**
     * 根据 ID 删除数据源
     *
     * @param id 数据源 ID
     */
    public void deleteById(int id)
    {
        // 删除之前，应该先取消该数据源的调度任务
        etlSourceRepo.findById(id).ifPresent(etlSource -> collectionScheduler.cancelTask(etlSource.getId()));
        etlSourceRepo.deleteById(id);
        eventPublisher.publishEvent(new EncryptionStatusInvalidatedEvent("source_deleted"));
    }

    /**
     * 检查数据源 ID 是否存在
     *
     * @param id 数据源 ID
     * @return 是否存在
     */
    public boolean existsById(int id)
    {
        return etlSourceRepo.existsById(id);
    }

    /**
     * 新建数据源对象，并自动创建调度任务
     *
     * @param etlSource 数据源对象
     * @return 保存后的数据源对象
     */
    public EtlSource create(EtlSource etlSource)
    {
        sourceAdapterRegistry.resolveForSave(etlSource, null);

        EtlSource save = etlSourceRepo.save(etlSource);
        eventPublisher.publishEvent(new EncryptionStatusInvalidatedEvent("source_created"));
        // 新采集源创建时，默认创建一个同步任务
        collectionScheduler.scheduleOrUpdateTask(etlSource);
        return save;
    }

    /**
     * 获取指定数据库下未采集的表元数据（含表注释）
     *
     * @param source 数据源对象
     * @param dbName 数据库名
     * @param existsSet 已采集表集合
     * @return 未采集表元数据列表
     */
    public List<TableMetaDto> getUncollectedTables(EtlSource source, String dbName, Set<String> existsSet)
    {
        try
        {
            List<TableMetaDto> result = new ArrayList<>();
            for (TableMetaDto meta : sourceAdapterRegistry.resolve(source)
                .listTables(credentialCipherService.toDecryptedSourceRef(source), dbName))
            {
                if (!isCollected(existsSet, meta.name()))
                {
                    result.add(meta);
                }
            }
            return result;
        }
        catch (SourceAccessException e)
        {
            log.warn("Failed to get uncollected tables for source {}: {}", source.getId(), e.getMessage());
            return null;
        }
    }

    private static boolean isCollected(Set<String> existsSet, String tableName)
    {
        return existsSet.contains(tableName) || existsSet.contains(tableName.toLowerCase(Locale.ROOT));
    }

    public List<EtlSource> findEnabledSources()
    {
        return etlSourceRepo.findByEnabled(true);
    }

    public List<EtlSource> findByIdIn(java.util.Collection<Integer> ids)
    {
        if (ids == null || ids.isEmpty())
        {
            return List.of();
        }
        return etlSourceRepo.findByIdIn(ids);
    }

    public Long getAllSources()
    {
        return etlSourceRepo.count();
    }
}
