package com.kangyang.start.service;

/**
 * WCAG 2.x 相对亮度与对比度（T1.2 品牌链路）。
 *
 * <p>业务口径只有这一处：主色对白底、{@code onPrimary} 对主色两处都按同一套公式算，
 * 前端只镜像展示结论，不再自己算一套色阶。冒烟脚本里另有一份独立实现，
 * 只用于交叉验证（±0.02），不是第二套业务口径。</p>
 */
public final class ContrastChecker {

    /** 正文可读性门槛：4.5:1（WCAG AA，正常字号）。 */
    public static final double MIN_RATIO = 4.5;

    /** 主色上的文字色候选：白 / 深墨色，谁对比度高用谁。 */
    public static final String ON_LIGHT = "#FFFFFF";
    public static final String ON_DARK = "#1F2733";

    private ContrastChecker() {
    }

    /** 两个 hex 颜色的对比度比值（1.0 ~ 21.0），与传入顺序无关。 */
    public static double ratio(String hexA, String hexB) {
        double la = luminance(parse(hexA));
        double lb = luminance(parse(hexB));
        double hi = Math.max(la, lb);
        double lo = Math.min(la, lb);
        return (hi + 0.05) / (lo + 0.05);
    }

    /** 主色对白底是否达标（正文可读性）。 */
    public static boolean passesOnWhite(String hex) {
        return ratio(hex, ON_LIGHT) >= MIN_RATIO;
    }

    /** 主色上的文字色：按对比度自动选白或深墨色。 */
    public static String onPrimary(String primaryHex) {
        return ratio(primaryHex, ON_LIGHT) >= ratio(primaryHex, ON_DARK) ? ON_LIGHT : ON_DARK;
    }

    /** 保留两位小数，供响应字段与话术使用。 */
    public static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static double luminance(int[] rgb) {
        return 0.2126 * channel(rgb[0]) + 0.7152 * channel(rgb[1]) + 0.0722 * channel(rgb[2]);
    }

    private static double channel(int v) {
        double c = v / 255.0;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** {@code #RRGGBB} → {@code {r,g,b}}。非法输入抛 {@link IllegalArgumentException}（调用方已先校验过）。 */
    static int[] parse(String hex) {
        if (hex == null || !hex.matches("^#[0-9A-Fa-f]{6}$")) {
            throw new IllegalArgumentException("不是 #RRGGBB 形式的颜色：" + hex);
        }
        return new int[]{
                Integer.parseInt(hex.substring(1, 3), 16),
                Integer.parseInt(hex.substring(3, 5), 16),
                Integer.parseInt(hex.substring(5, 7), 16)
        };
    }

    /** 把 {@code hex} 朝 {@code target} 混合 {@code t}（0~1），返回大写 hex。色阶与 dark 档都用它。 */
    static String mix(String hex, String target, double t) {
        int[] a = parse(hex);
        int[] b = parse(target);
        StringBuilder sb = new StringBuilder("#");
        for (int i = 0; i < 3; i++) {
            int v = (int) Math.round(a[i] * (1 - t) + b[i] * t);
            sb.append(String.format("%02X", Math.max(0, Math.min(255, v))));
        }
        return sb.toString();
    }
}
