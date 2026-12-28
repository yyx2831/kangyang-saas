package com.kangyang.core.auth;

import java.time.LocalDateTime;

/**
 * 授权行生效期的三档判定（v5.0 落地，v5.1 提为内核公共判定）。
 *
 * <p>三档：{@code FUTURE}（还没开始）/ {@code EXPIRED}（已结束）/ {@code ACTIVE}（此刻有效）。
 * 左闭右开：{@code now >= from} 且 {@code now < to} 才算有效；{@code from} 为空＝立即生效，{@code to} 为空＝长期有效。</p>
 *
 * <p>为什么必须全项目只有一份：v5.0 的账号授权明细与「单条改期」共用它，v5.1 的换档影响预演也要判
 * 「这行此刻是否在生效期」。抄一份就会漂移——运营页写「生效中」、预演说「已过期」，两页互相打脸是最难查的账。</p>
 */
public final class GrantPeriod {

    private GrantPeriod() {
    }

    public static String stateOf(LocalDateTime from, LocalDateTime to, LocalDateTime now) {
        if (from != null && now.isBefore(from)) {
            return "FUTURE";
        }
        if (to != null && !now.isBefore(to)) {
            return "EXPIRED";
        }
        return "ACTIVE";
    }
}
