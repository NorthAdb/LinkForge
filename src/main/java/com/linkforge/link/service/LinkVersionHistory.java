package com.linkforge.link.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linkforge.common.exception.BizException;
import com.linkforge.link.dto.ShortLinkDetail.VariantView;
import com.linkforge.link.entity.ShortLink;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

/** Stores immutable routing snapshots. The caller holds the link lock on writes. */
@Component
@RequiredArgsConstructor
public class LinkVersionHistory {
    public enum Operation { CREATE, PATCH, ENABLE, DISABLE, ROLLBACK, MIGRATED }

    public record Snapshot(long version, Long actorId, Operation operation, Long sourceVersion,
                           LocalDateTime recordedAt, String originalUrl, List<VariantView> variants) {}

    private static final TypeReference<List<VariantView>> VARIANTS = new TypeReference<>() {};
    private static final String SELECT = """
            SELECT link_version, actor_id, operation, source_version, recorded_at, original_url, variants
            FROM lf_link_version WHERE link_id = ? AND tenant_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    void append(ShortLink link, List<VariantView> variants, long actorId, Operation operation, Long sourceVersion) {
        try {
            jdbc.update("""
                    INSERT INTO lf_link_version
                        (link_id, link_version, tenant_id, actor_id, operation, source_version,
                         recorded_at, original_url, variants)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, link.getId(), link.getLinkVersion(), link.getTenantId(), actorId, operation.name(),
                    sourceVersion, LocalDateTime.now(), link.getOriginalUrl(),
                    objectMapper.writeValueAsString(variants == null ? List.of() : variants));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("could not serialize link version", ex);
        }
    }

    Snapshot get(ShortLink link, long version) {
        return jdbc.query(SELECT + " AND link_version = ?", this::read, link.getId(), link.getTenantId(), version)
                .stream().findFirst().orElseThrow(() -> new BizException(404, "link version not found"));
    }

    public Snapshot routingSnapshot(ShortLink link) {
        return get(link, link.getLinkVersion());
    }

    List<Snapshot> list(ShortLink link, Long beforeVersion) {
        String order = " ORDER BY link_version DESC LIMIT 20";
        if (beforeVersion == null) {
            return jdbc.query(SELECT + order, this::read, link.getId(), link.getTenantId());
        }
        return jdbc.query(SELECT + " AND link_version < ?" + order,
                this::read, link.getId(), link.getTenantId(), beforeVersion);
    }

    private Snapshot read(ResultSet rs, int row) throws SQLException {
        try {
            return new Snapshot(rs.getLong("link_version"), rs.getObject("actor_id", Long.class),
                    Operation.valueOf(rs.getString("operation")), rs.getObject("source_version", Long.class),
                    rs.getObject("recorded_at", LocalDateTime.class), rs.getString("original_url"),
                    objectMapper.readValue(rs.getString("variants"), VARIANTS));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("could not read link version", ex);
        }
    }
}
