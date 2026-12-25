package com.linkforge.link.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.linkforge.common.exception.BizException;
import com.linkforge.link.dto.LinkPreviewRequest;
import com.linkforge.link.dto.LinkPreviewResponse;
import com.linkforge.link.dto.ShortLinkDetail;
import com.linkforge.link.dto.VariantSpec;
import com.linkforge.link.entity.LinkVariant;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.mapper.ShortLinkMapper;
import com.linkforge.link.service.LinkVersionHistory.Operation;
import com.linkforge.link.service.LinkVersionHistory.Snapshot;
import com.linkforge.link.support.LinkValidations;
import com.linkforge.link.support.MatchRule;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Draft/version routing preview, version history inspection, and transactional
 * version rollback coordinated with {@link LinkVersionHistory}.
 */
@Service
@RequiredArgsConstructor
public class LinkRoutingVersionService {

    private final ShortLinkCrudService crudService;
    private final ShortLinkMapper shortLinkMapper;
    private final TransactionTemplate transactionTemplate;
    private final LinkVersionHistory versionHistory;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LinkPreviewResponse preview(String code, LinkPreviewRequest request) {
        ShortLink owned = crudService.getOwnedLink(code);
        if (request.draft() != null && request.version() != null) {
            throw new BizException("select either a draft or a published version");
        }
        if (!MatchRule.DEVICES.contains(request.device()) || !MatchRule.OS_VALUES.contains(request.os())) {
            throw new BizException("unsupported preview device or operating system");
        }

        Long version = null;
        String originalUrl;
        List<LinkVariant> variants;
        if (request.draft() != null) {
            originalUrl = request.draft().originalUrl().trim();
            LinkValidations.requireHttpUrl(originalUrl);
            crudService.rejectBlockedTarget(originalUrl);
            variants = crudService.validateVariants(request.draft().variants());
        } else {
            version = request.version() == null ? owned.getLinkVersion() : request.version();
            Snapshot snapshot = versionHistory.get(owned, version);
            originalUrl = snapshot.originalUrl();
            variants = routeVariants(snapshot);
        }

        var selection = MatchRule.selectCandidates(variants, request.device(), request.os(),
                MatchRule.primaryTag(request.language()), request.at().toInstant());
        if (selection.candidates().isEmpty()) {
            return new LinkPreviewResponse(version, originalUrl, LinkPreviewResponse.Fallback.SINGLE_TARGET,
                    List.of());
        }
        int totalWeight = selection.candidates().stream().mapToInt(LinkVariant::getWeight).sum();
        var candidates = selection.candidates().stream()
                .map(v -> new LinkPreviewResponse.Candidate(v.getVariantKey(), v.getTargetUrl(),
                        v.getWeight(), (double) v.getWeight() / totalWeight))
                .toList();
        return new LinkPreviewResponse(version, originalUrl,
                selection.fallbackToAll() ? LinkPreviewResponse.Fallback.NO_MATCH_USE_ALL : null, candidates);
    }

    public List<Snapshot> versions(String code, Long beforeVersion) {
        return versionHistory.list(crudService.getOwnedLink(code), beforeVersion);
    }

    public Snapshot version(String code, long version) {
        return versionHistory.get(crudService.getOwnedLink(code), version);
    }

    public ShortLinkDetail rollback(String code, long sourceVersion, long expectedVersion) {
        ShortLink owned = crudService.getOwnedLink(code);
        long actor = ShortLinkCrudService.requireUser().getUserId();
        ShortLinkDetail restored = transactionTemplate.execute(status -> {
            ShortLink link = crudService.lockLink(owned);
            ShortLinkCrudService.checkVersion(expectedVersion, link);
            Snapshot source = versionHistory.get(link, sourceVersion);
            LinkValidations.requireHttpUrl(source.originalUrl());
            crudService.rejectBlockedTarget(source.originalUrl());
            var specs = source.variants().stream().map(view -> {
                var spec = new VariantSpec();
                spec.setKey(view.key());
                spec.setUrl(view.url());
                spec.setWeight(view.weight());
                spec.setMatchRule(view.matchRule());
                return spec;
            }).toList();
            List<LinkVariant> replacement = crudService.validateVariants(specs);
            shortLinkMapper.update(null, new LambdaUpdateWrapper<ShortLink>()
                    .eq(ShortLink::getId, link.getId())
                    .set(ShortLink::getOriginalUrl, source.originalUrl())
                    .set(ShortLink::getLinkVersion, link.getLinkVersion() + 1)
                    .set(ShortLink::getUpdatedAt, LocalDateTime.now()));
            crudService.replaceVariants(link, replacement);
            return crudService.recordVersion(link.getId(), actor, Operation.ROLLBACK, sourceVersion);
        });
        crudService.invalidateAfterWrite(code, restored.getOriginalUrl());
        return restored;
    }

    static List<LinkVariant> routeVariants(Snapshot snapshot) {
        return snapshot.variants().stream().map(view -> {
            var variant = new LinkVariant();
            variant.setVariantKey(view.key());
            variant.setTargetUrl(view.url());
            variant.setWeight(view.weight());
            variant.setMatchRule(view.matchRule());
            return variant;
        }).toList();
    }
}
