package com.linkforge.stats.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.linkforge.stats.entity.ClickLog;
import com.linkforge.stats.dto.VersionClickReport;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ClickLogMapper extends BaseMapper<ClickLog> {

    @Select("""
            <script>
            SELECT link_version AS version, variant COLLATE utf8mb4_0900_bin AS variant, COUNT(*) AS clicks
            FROM lf_click_log
            WHERE link_id = #{linkId} AND clicked_at &gt;= #{from} AND clicked_at &lt;= #{asOf}
            <if test="version != null">AND link_version = #{version}</if>
            GROUP BY link_version, variant COLLATE utf8mb4_0900_bin
            ORDER BY link_version DESC, variant ASC
            </script>
            """)
    List<VersionClickReport.Bucket> selectByVersion(@Param("linkId") long linkId,
                                                     @Param("version") Long version,
                                                     @Param("from") java.time.LocalDateTime from,
                                                     @Param("asOf") java.time.LocalDateTime asOf);

    /**
     * Bounded lookback scan backed by idx_click_log_event_clicked_id
     * (event_id, clicked_at, id). Walks sync-written rows (event_id IS NULL)
     * within the lookback window in index order without filesort, skipping any
     * row already recorded in lf_consumed_event.
     */
    @Select("SELECT l.* FROM lf_click_log l "
            + "WHERE l.event_id IS NULL "
            + "AND l.clicked_at >= #{cutoff} "
            + "AND NOT EXISTS (SELECT 1 FROM lf_consumed_event c WHERE c.event_id = CONCAT('log-', l.id)) "
            + "ORDER BY l.clicked_at ASC, l.id ASC LIMIT #{limit}")
    List<ClickLog> selectUnconsumed(@Param("cutoff") java.time.LocalDateTime cutoff,
                                    @Param("limit") int limit);

    @Select("SELECT COUNT(DISTINCT ip) FROM lf_click_log "
            + "WHERE link_id = #{linkId} AND clicked_at >= #{from} AND clicked_at < #{toExclusive}")
    long countDistinctIps(@Param("linkId") Long linkId,
                          @Param("from") java.time.LocalDateTime from,
                          @Param("toExclusive") java.time.LocalDateTime toExclusive);

    @Select("SELECT DATE(clicked_at) stat_date, COUNT(DISTINCT ip) uv FROM lf_click_log "
            + "WHERE link_id = #{linkId} AND clicked_at >= #{from} AND clicked_at < #{toExclusive} "
            + "GROUP BY DATE(clicked_at)")
    List<com.linkforge.stats.dto.DailyUv> selectDailyUv(@Param("linkId") Long linkId,
                                                        @Param("from") java.time.LocalDateTime from,
                                                        @Param("toExclusive") java.time.LocalDateTime toExclusive);

    /**
     * Batch 3b + P2-A raw export: id-cursor batches inside the window, ascending id
     * (insertion order). The caller streams batches directly to the HTTP output
     * stream and stops at its row cap; no unbounded select ever runs for an export.
     */
    @Select("SELECT * FROM lf_click_log "
            + "WHERE link_id = #{linkId} AND clicked_at >= #{from} AND clicked_at < #{toExclusive} "
            + "AND id > #{lastId} ORDER BY id ASC LIMIT #{limit}")
    List<ClickLog> selectExportBatch(@Param("linkId") Long linkId,
                                     @Param("from") java.time.LocalDateTime from,
                                     @Param("toExclusive") java.time.LocalDateTime toExclusive,
                                     @Param("lastId") long lastId,
                                     @Param("limit") int limit);

    /**
     * Bounded index-only probe for streaming CSV export: returns {@code 1} if
     * strictly more than {@code maxRows} rows exist in the window, or {@code null}
     * otherwise. Lets the controller set {@code X-Export-Truncated} before streaming
     * begins without buffering rows in memory.
     */
    @Select("SELECT 1 FROM lf_click_log "
            + "WHERE link_id = #{linkId} AND clicked_at >= #{from} AND clicked_at < #{toExclusive} "
            + "LIMIT 1 OFFSET #{maxRows}")
    Integer probeExportOverflow(@Param("linkId") Long linkId,
                                @Param("from") java.time.LocalDateTime from,
                                @Param("toExclusive") java.time.LocalDateTime toExclusive,
                                @Param("maxRows") int maxRows);

    /**
     * Per-day click counts from the same detail rows as {@link #selectDailyUv}:
     * the stats response reads its whole daily series from lf_click_log so the
     * clicks and UV columns of a day always describe the same set of clicks.
     */
    @Select("SELECT DATE(clicked_at) stat_date, COUNT(*) clicks FROM lf_click_log "
            + "WHERE link_id = #{linkId} AND clicked_at >= #{from} AND clicked_at < #{toExclusive} "
            + "GROUP BY DATE(clicked_at)")
    List<com.linkforge.stats.dto.DailyClickCount> selectDailyClicks(@Param("linkId") Long linkId,
                                                                    @Param("from") java.time.LocalDateTime from,
                                                                    @Param("toExclusive") java.time.LocalDateTime toExclusive);
}
