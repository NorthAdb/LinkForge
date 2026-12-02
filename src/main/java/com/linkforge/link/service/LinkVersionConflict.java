package com.linkforge.link.service;

import com.linkforge.common.exception.BizException;
import lombok.Getter;

@Getter
public class LinkVersionConflict extends BizException {
    private final long currentVersion;

    public LinkVersionConflict(long currentVersion) {
        super(409, "LINK_VERSION_CONFLICT: reload the link before retrying");
        this.currentVersion = currentVersion;
    }
}
