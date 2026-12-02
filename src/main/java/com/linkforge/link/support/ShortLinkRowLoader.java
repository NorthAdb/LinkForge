package com.linkforge.link.support;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.linkforge.link.entity.ShortLink;
import com.linkforge.link.mapper.ShortLinkMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The current row for one redirect or unlock. Every request reads this
 * independently, before sharing any immutable routing snapshot.
 */
@Component
@RequiredArgsConstructor
public class ShortLinkRowLoader {

    private final ShortLinkMapper shortLinkMapper;

    public ShortLink load(String code) {
        return shortLinkMapper.selectOne(new LambdaQueryWrapper<ShortLink>().eq(ShortLink::getCode, code));
    }
}
