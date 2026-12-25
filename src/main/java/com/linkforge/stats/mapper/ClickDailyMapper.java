package com.linkforge.stats.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.linkforge.stats.entity.ClickDaily;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;

/**
 * Async-consumer daily aggregate table ({@code lf_click_daily}).
 *
 * <p>Retained for consumer-side reconciliation and delivery verification (used by
 * {@code ClickStatsService.consume}, {@code ClickIdempotencyIT},
 * {@code ClickLogReconcilerIT}, {@code AbReportIT}, and CI drills
 * {@code click-reconciliation-drill.sh} / {@code rabbit-migration-drill.sh} /
 * {@code redirect-baseline.sh}). Public {@code /stats} reads query
 * {@code lf_click_log} directly for transactional PV/UV consistency, backed by
 * V23's covering index {@code idx_click_log_link_time_ip (link_id, clicked_at, ip)}.
 */
@Mapper
public interface ClickDailyMapper extends BaseMapper<ClickDaily> {

    @Insert("INSERT INTO lf_click_daily(tenant_id, link_id, code, stat_date, clicks) "
            + "VALUES(#{tenantId}, #{linkId}, #{code}, #{statDate}, 1) "
            + "ON DUPLICATE KEY UPDATE clicks = clicks + 1")
    int incrementClick(@Param("tenantId") Long tenantId,
                       @Param("linkId") Long linkId,
                       @Param("code") String code,
                       @Param("statDate") LocalDate statDate);

    @Select("SELECT IFNULL(SUM(clicks), 0) FROM lf_click_daily WHERE link_id = #{linkId}")
    long sumClicks(@Param("linkId") Long linkId);
}
