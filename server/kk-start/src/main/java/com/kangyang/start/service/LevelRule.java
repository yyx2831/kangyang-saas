package com.kangyang.start.service;

import java.math.BigDecimal;

/**
 * v5.59：评估总分 → 能力等级的**项目内演示分档**（不是国标原文，落地前须与机构 / 量表版本确认）。
 *
 * <p>只对民政能力评估量表 {@code MZ_42195} 生效，分越高能力越好：
 * ≥90 能力完好 / 70–89 轻度失能 / 50–69 中度失能 / 30–49 重度失能 / <30 完全失能。
 *
 * <p>两条边界：① 换 {@code scaleVersion} 时旧分数不可比，等级也要按新版本重判，所以规则说明里带着“演示口径”这个前缀；
 * ② 人工填的 level 优先于自动分档——量表可能带分项加权，凭总分一刀切只是兜底。
 */
public final class LevelRule {

    /** 唯一生效的量表标识（和 {@code assessments.scale_code} 同值） */
    public static final String SCALE = "MZ_42195";

    /** 规则原文：前端原样展示，别在别处再拼一份 */
    public static final String RULE =
            "MZ_42195 演示分档：≥90 能力完好 / 70–89 轻度失能 / 50–69 中度失能 / 30–49 重度失能 / <30 完全失能（项目演示口径，待机构确认）";

    private LevelRule() {
    }

    /**
     * 命中返回等级标签；量表不是 {@link #SCALE} 或分数为空返回 {@code null}（表示“这条不该自动判定”）。
     */
    public static String judge(String scaleCode, BigDecimal score) {
        if (scaleCode == null || score == null || !SCALE.equalsIgnoreCase(scaleCode.trim())) {
            return null;
        }
        double v = score.doubleValue();
        if (v >= 90) {
            return "能力完好";
        }
        if (v >= 70) {
            return "轻度失能";
        }
        if (v >= 50) {
            return "中度失能";
        }
        if (v >= 30) {
            return "重度失能";
        }
        return "完全失能";
    }

    /** 量表没定义自动分档时的统一说法（不静默留空，让人知道该自己填） */
    public static String noRule(String scaleCode) {
        return (scaleCode == null || scaleCode.isBlank() ? "该量表" : scaleCode.trim())
                + " 未定义自动分档，等级需人工填写";
    }
}
