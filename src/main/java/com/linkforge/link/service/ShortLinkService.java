package com.linkforge.link.service;

import com.linkforge.common.result.PageResponse;
import com.linkforge.link.dto.CreateShortLinkRequest;
import com.linkforge.link.dto.CreateShortLinkResponse;
import com.linkforge.link.dto.ImportResponse;
import com.linkforge.link.dto.LinkPreviewRequest;
import com.linkforge.link.dto.LinkPreviewResponse;
import com.linkforge.link.dto.ShortLinkDetail;
import com.linkforge.link.dto.UpdateShortLinkRequest;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.service.LinkVersionHistory.Snapshot;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * Thin delegating facade preserving the historical {@code ShortLinkService}
 * API while delegating to the four cohesive link-domain services:
 * {@link ShortLinkCrudService}, {@link RedirectResolutionService},
 * {@link LinkRoutingVersionService}, and {@link LinkBulkImportService}.
 */
@Service
@RequiredArgsConstructor
public class ShortLinkService {

    private final ShortLinkCrudService crudService;
    private final RedirectResolutionService redirectService;
    private final LinkRoutingVersionService routingVersionService;
    private final LinkBulkImportService bulkImportService;

    public record UnlockResult(ShortLink link, String cookieValue) {
        public boolean unlocked() {
            return cookieValue != null;
        }

        public boolean protectedLink() {
            return link != null && link.getAccessPasswordHash() != null;
        }
    }

    public CreateShortLinkResponse create(CreateShortLinkRequest request, String idempotencyKey) {
        return crudService.create(request, idempotencyKey);
    }

    public PageResponse<ShortLinkDetail> list(int page, int size, String keyword, String tag) {
        return crudService.list(page, size, keyword, tag);
    }

    public String exportOwnCsv(String keyword, String tag) {
        return crudService.exportOwnCsv(keyword, tag);
    }

    public ImportResponse importCsv(MultipartFile file, String idempotencyKey) {
        return bulkImportService.importCsv(file, idempotencyKey);
    }

    public ShortLinkDetail detail(String code) {
        return crudService.getDetail(code);
    }

    public ShortLinkDetail update(String code, UpdateShortLinkRequest request) {
        return crudService.update(code, request);
    }

    public LinkPreviewResponse preview(String code, LinkPreviewRequest request) {
        return routingVersionService.preview(code, request);
    }

    public List<Snapshot> versions(String code, Long beforeVersion) {
        return routingVersionService.versions(code, beforeVersion);
    }

    public Snapshot version(String code, long version) {
        return routingVersionService.version(code, version);
    }

    public ShortLinkDetail rollback(String code, long sourceVersion, long expectedVersion) {
        return routingVersionService.rollback(code, sourceVersion, expectedVersion);
    }

    public void disable(String code) {
        crudService.disable(code);
    }

    public void enable(String code) {
        crudService.enable(code);
    }

    public void delete(String code) {
        crudService.delete(code);
    }

    public RedirectOutcome resolveForGet(String code, HttpServletRequest request) {
        return redirectService.resolveRedirect(code, request);
    }

    public RedirectOutcome resolveForProbe(String code, HttpServletRequest request) {
        return redirectService.resolveHead(code, request);
    }

    public UnlockResult unlock(String code, String password, HttpServletRequest request) {
        return redirectService.unlock(code, password, request);
    }

    public ShortLink requireExisting(String code) {
        return crudService.requireExisting(code);
    }

    ShortLink getOwnedLink(String code) {
        return crudService.getOwnedLink(code);
    }

    static long jitteredTtlSeconds(long baseSeconds, long jitterSeconds) {
        return ShortLinkCrudService.jitteredTtlSeconds(baseSeconds, jitterSeconds);
    }
}
