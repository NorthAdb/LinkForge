package com.linkforge.stats.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.linkforge.stats.entity.Outbox;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface OutboxMapper extends BaseMapper<Outbox> {

    /**
     * Claims due PENDING rows and expired PROCESSING leases using FOR UPDATE SKIP LOCKED.
     * Must be invoked inside a short claim transaction that immediately transitions the
     * returned IDs via {@link #markProcessing(List, int)} and commits before broker I/O.
     */
    @Select("SELECT * FROM lf_outbox "
            + "WHERE (status = 'PENDING' AND (next_attempt_at IS NULL OR next_attempt_at <= NOW())) "
            + "OR (status = 'PROCESSING' AND (locked_until IS NULL OR locked_until <= NOW())) "
            + "ORDER BY id ASC LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<Outbox> selectClaimableBatch(@Param("limit") int limit);

    @Update("""
            <script>
            UPDATE lf_outbox
            SET status = 'PROCESSING',
                locked_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND)
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
            </script>
            """)
    int markProcessing(@Param("ids") List<Long> ids, @Param("leaseSeconds") int leaseSeconds);

    // Status guards (T-M3 + P2 lease): every mark* is a CAS on the row currently
    // being PROCESSING (leased). A row another instance already SENT or FAILED
    // can never be flipped back or re-counted.
    @Update("UPDATE lf_outbox SET status = 'SENT', sent_at = NOW(), locked_until = NULL "
            + "WHERE id = #{id} AND status = 'PROCESSING'")
    int markSent(@Param("id") long id);

    @Update("UPDATE lf_outbox SET status = 'FAILED', locked_until = NULL "
            + "WHERE id = #{id} AND status = 'PROCESSING'")
    int markFailed(@Param("id") long id);

    @Update("UPDATE lf_outbox SET status = 'PENDING', attempts = attempts + 1, "
            + "next_attempt_at = DATE_ADD(NOW(), INTERVAL #{backoffSeconds} SECOND), "
            + "locked_until = NULL WHERE id = #{id} AND status = 'PROCESSING'")
    int markRetry(@Param("id") long id, @Param("backoffSeconds") long backoffSeconds);

    /**
     * Retention cleanup. {@code sent_at} is written with {@code NOW()}, so the cutoff
     * is the DB clock too. Only terminal SENT rows; PENDING / PROCESSING / FAILED stay.
     */
    @Delete("DELETE FROM lf_outbox WHERE status = 'SENT' AND sent_at IS NOT NULL "
            + "AND sent_at < DATE_SUB(NOW(), INTERVAL #{retentionSeconds} SECOND) LIMIT #{limit}")
    int deleteSentOlderThan(@Param("retentionSeconds") long retentionSeconds, @Param("limit") int limit);
}
