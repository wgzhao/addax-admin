package com.wgzhao.addax.admin.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import tools.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Data;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * One immutable attempt to execute a collection definition.
 */
@Entity
@Table(name = "etl_execution")
@Data
public class EtlExecution
{
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tid", nullable = false)
    private Long tid;

    @Column(name = "job_queue_id")
    private Long jobQueueId;

    @Column(name = "attempt_no", nullable = false)
    private Integer attemptNo;

    @Column(name = "biz_date", nullable = false)
    private LocalDate bizDate;

    @Column(name = "source_db", length = 64)
    private String sourceDb;

    @Column(name = "source_table", length = 255)
    private String sourceTable;

    /**
     * Historical snapshot only: rows written before the source code was retired still carry it.
     * New executions leave it null; source identity is {@link #sourceId}.
     */
    @Column(name = "source_code", length = 50)
    private String sourceCode;

    @Column(name = "source_name", length = 200)
    private String sourceName;

    /**
     * Stable source identity at execution time. Old rows do not have it and fall back to the
     * definition's sid; new rows never depend on the display-only source code.
     */
    @Column(name = "source_id")
    private Integer sourceId;

    @Column(name = "target_db", length = 64)
    private String targetDb;

    @Column(name = "target_table", length = 255)
    private String targetTable;

    @Column(name = "target_code", length = 50)
    private String targetCode;

    @Column(name = "target_name", length = 200)
    private String targetName;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @Column(name = "snapshot_version", nullable = false)
    private Integer snapshotVersion;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "config_snapshot", columnDefinition = "jsonb", nullable = false)
    private JsonNode configSnapshot;

    @Column(name = "job_digest", length = 64)
    private String jobDigest;

    /**
     * Exact JSON handed to addax for this attempt. Ignored on the execution list: that list is
     * readable by every authenticated role, while the job carries connection credentials. It is
     * exposed only by the operate-gated job endpoint.
     */
    @JsonIgnore
    @Column(name = "job_snapshot")
    private String jobSnapshot;

    /**
     * Whether this attempt stored the exact job JSON. The list exposes only this flag; the JSON
     * itself stays behind the operate-gated per-execution endpoint.
     */
    public boolean isHasJobSnapshot()
    {
        return jobSnapshot != null && !jobSnapshot.isBlank();
    }

    /**
     * One-time secret embedded in the addax {@code jobName} so a report can be tied to this attempt.
     * Never serialize it: the execution list is readable by every authenticated role.
     */
    @JsonIgnore
    @Column(name = "report_token", length = 64)
    private String reportToken;

    /**
     * Set when a report is accepted for this attempt. This is the durable one-shot gate: unlike a
     * Redis TTL it never expires, so a captured token cannot be replayed into historical statistics.
     */
    @JsonIgnore
    @Column(name = "report_received_at")
    private LocalDateTime reportReceivedAt;

    @Column(name = "error_message")
    private String errorMessage;
}
