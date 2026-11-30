package com.wgzhao.addax.admin.service;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.wgzhao.addax.admin.common.FailureStage;
import com.wgzhao.addax.admin.common.JourKind;
import com.wgzhao.addax.admin.model.EtlJour;
import com.wgzhao.addax.admin.repository.EtlJourRepo;
import com.wgzhao.addax.admin.repository.VwEtlTableWithSourceRepo;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 采集流水服务类，负责采集任务流水的记录与状态管理
 */
@Service
@AllArgsConstructor
public class EtlJourService
{
    private final EtlJourRepo etlJourRepo;
    private final VwEtlTableWithSourceRepo tableRepo;
    private final ObjectMapper objectMapper;
    private final FailureRecorder failureRecorder;

    /**
     * 新增一条采集流水
     *
     * @param taskId 任务ID
     * @param jourKind 流水类型
     * @param cmd 执行命令
     * @return 新增的流水对象
     */
    @Transactional
    public EtlJour addJour(long taskId, String jourKind, String cmd)
    {
        return addJour(taskId, null, jourKind, cmd);
    }

    /**
     * Add an operation record tied to the exact execution attempt that produced it.
     */
    @Transactional
    public EtlJour addJour(long taskId, Long executionId, String jourKind, String cmd)
    {
        EtlJour jour = new EtlJour();
        jour.setTid(taskId);
        jour.setExecutionId(executionId);
        if (executionId == null) {
            tableRepo.findById(taskId).ifPresent(table -> {
                ObjectNode snapshot = objectMapper.createObjectNode();
                snapshot.put("sourceDb", table.getSourceDb());
                snapshot.put("sourceTable", table.getSourceTable());
                snapshot.put("sourceName", table.getName());
                snapshot.put("targetDb", table.getTargetDb());
                snapshot.put("targetTable", table.getTargetTable());
                snapshot.put("targetCode", table.getTargetCode());
                snapshot.put("targetName", table.getTargetName());
                jour.setContextSnapshot(snapshot);
            });
        }
        jour.setKind(jourKind);
        jour.setCmd(cmd);
        jour.setStartAt(LocalDateTime.now());
        return etlJourRepo.save(jour);
    }

    /**
     * Fillback submissions record the batch id and the requested dates as structured data, so the
     * fillback tab can list past submissions without depending on the human-readable cmd wording.
     * Rows written before this overload only carry the cmd line; the history reader falls back to it.
     */
    @Transactional
    public EtlJour addFillbackJour(long taskId, String cmd, String batchId, String submitter,
        List<LocalDate> dates, int enqueued)
    {
        EtlJour jour = addJour(taskId, JourKind.FILLBACK, cmd);
        if (jour.getContextSnapshot() instanceof ObjectNode snapshot) {
            snapshot.put("fillback_batch_id", batchId);
            snapshot.put("fillback_submitter", submitter);
            snapshot.put("fillback_enqueued", enqueued);
            if (dates != null && !dates.isEmpty()) {
                snapshot.put("fillback_start_date", dates.getFirst().toString());
                snapshot.put("fillback_end_date", dates.getLast().toString());
                var dateArray = snapshot.putArray("fillback_dates");
                dates.forEach(date -> dateArray.add(date.toString()));
            }
            etlJourRepo.save(jour);
        }
        return jour;
    }

    /**
     * 补充流水的成功状态信息
     *
     * @param jour 流水对象
     */
    @Transactional
    public void successJour(EtlJour jour)
    {
        jour.setStatus(true);
        jour.setDuration(Duration.between(jour.getStartAt(), LocalDateTime.now()).toSeconds());
        etlJourRepo.save(jour);
    }

    /**
     * 补充流水的失败状态信息
     *
     * @param jour 流水对象
     * @param errorMsg 错误信息
     */
    @Transactional
    public void failJour(EtlJour jour, String errorMsg)
    {
        failJour(jour, errorMsg, FailureEvidence.create());
    }

    /**
     * Mark the journal row failed and record the matching failure fact. The journal is an operation
     * log; the fact is the durable, queryable evidence used by the UI.
     */
    @Transactional
    public void failJour(EtlJour jour, String errorMsg, FailureEvidence evidence)
    {
        jour.setStatus(false);
        jour.setErrorMsg(errorMsg);
        jour.setDuration(Duration.between(jour.getStartAt(), LocalDateTime.now()).toSeconds());
        etlJourRepo.save(jour);
        FailureEvidence ev = evidence == null ? FailureEvidence.create() : evidence;
        if (!ev.hasStage()) {
            ev.stage(FailureStage.fromJourKind(jour.getKind()));
        }
        if (ev.executionId() == null && jour.getExecutionId() != null) {
            ev.execution(jour.getExecutionId());
        }
        if (ev.runType() == null) {
            ev.runType(JourKind.FILLBACK.equals(jour.getKind()) ? "FILLBACK" : "NORMAL");
        }
        if (ev.occurredAt() == null && jour.getStartAt() != null) {
            ev.occurredAt(jour.getStartAt().plusSeconds(jour.getDuration() == null ? 0 : jour.getDuration()));
        }
        failureRecorder.record(jour.getTid(), errorMsg, ev);
    }

    /**
     * 只把操作流水标记为失败，不写失败事实。
     *
     * <p>目标端准备阶段使用：适配器把失败原因返回给调用方，由调用方按最具体的阶段记录唯一一条
     * 失败事实，避免“分区失败”和“准备失败”各记一条。</p>
     */
    @Transactional
    public void failJourOnly(EtlJour jour, String errorMsg)
    {
        jour.setStatus(false);
        jour.setErrorMsg(errorMsg);
        jour.setDuration(Duration.between(jour.getStartAt(), LocalDateTime.now()).toSeconds());
        etlJourRepo.save(jour);
    }

    /**
     * 保存流水对象
     *
     * @param etlJour 流水对象
     */
    public void saveJour(EtlJour etlJour)
    {
        etlJourRepo.save(etlJour);
    }

    /**
     * 根据表ID删除所有流水
     *
     * @param tableId 表ID
     */
    public void deleteByTid(long tableId)
    {
        etlJourRepo.deleteAllByTid(tableId);
    }

    public EtlJour getLastByTidWithKind(long tableId, String kind)
    {
        if (kind == null || kind.isEmpty()) {
            kind = JourKind.COLLECT;
        }
        return etlJourRepo.findFirstByTidAndKindOrderByIdDesc(tableId, kind).orElse(null);
    }
}
