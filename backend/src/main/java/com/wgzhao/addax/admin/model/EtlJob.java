package com.wgzhao.addax.admin.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "etl_job")
@Setter
@Getter
@Data
@AllArgsConstructor
@NoArgsConstructor
public class EtlJob
{
    @Id
    long tid;

    String job;

    /**
     * Business date this template was rendered for. Execution reuses the cached template only when
     * this equals the run's effective date; otherwise the template was produced for another period
     * and would carry the wrong partition path and frozen {@code biz_*} values.
     */
    @Column(name = "generated_for_date")
    LocalDate generatedForDate;

    /**
     * Collection calendar the template was generated under, so a calendar change is not mistaken
     * for a still-valid cache.
     */
    @Column(name = "generated_calendar")
    String generatedCalendar;
}
