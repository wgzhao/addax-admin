package com.wgzhao.addax.admin.repository;

import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface VwEtlTableWithSourceRepo
    extends JpaRepository<VwEtlTableWithSource, Long>, JpaSpecificationExecutor<VwEtlTableWithSource>
{
    /**
     * Source-level concurrency gate values for a dispatch cycle, loaded in one query instead of one
     * view lookup per pending job per worker.
     */
    interface MaxConcurrency
    {
        Long getId();

        Integer getMaxConcurrency();
    }

    @Query("select v.id as id, v.maxConcurrency as maxConcurrency from VwEtlTableWithSource v where v.id in :ids")
    List<MaxConcurrency> findMaxConcurrencyByIds(@Param("ids") List<Long> ids);

    Page<VwEtlTableWithSource> findByEnabledIsTrueAndStatusAndFilterColumnContaining(String status, String filterContent, Pageable pageable);

    Page<VwEtlTableWithSource> findByEnabledIsTrueAndStatusInAndFilterColumnContaining(List<String> statuses, String filterContent, Pageable pageable);

    Page<VwEtlTableWithSource> findByEnabledIsTrueAndStatusIn(List<String> statuses, Pageable pageable);

    Page<VwEtlTableWithSource> findByEnabledIsTrueAndFilterColumnContaining(String filterContent, Pageable pageable);

    Page<VwEtlTableWithSource> findByEnabledIsTrue(Pageable pageable);

    // 支持按数据源ID分页查询（sid = source id）
    Page<VwEtlTableWithSource> findBySidAndEnabledIsTrueAndStatusAndFilterColumnContaining(int sid, String status, String filterContent, Pageable pageable);

    Page<VwEtlTableWithSource> findBySidAndEnabledIsTrueAndStatusInAndFilterColumnContaining(int sid, List<String> statuses, String filterContent,
        Pageable pageable);

    Page<VwEtlTableWithSource> findBySidAndEnabledIsTrueAndStatusIn(int sid, List<String> statuses, Pageable pageable);

    Page<VwEtlTableWithSource> findBySidAndEnabledIsTrueAndFilterColumnContaining(int sid, String filterContent, Pageable pageable);

    Page<VwEtlTableWithSource> findBySidAndEnabledIsTrue(int sid, Pageable pageable);

    List<VwEtlTableWithSource> findBySidAndSourceDbAndRetiredAtIsNull(int sid, String db);

    List<VwEtlTableWithSource> findByEnabledTrueAndStatusNotAndRetiredAtIsNull(String status);

    List<VwEtlTableWithSource> findBySidAndEnabledTrueAndStatusNotAndRetiredAtIsNull(int sid, String status);
}
