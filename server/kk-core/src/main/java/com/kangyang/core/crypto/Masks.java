package com.kangyang.core.crypto;

/**
 * 展示脱敏。库里存密文，接口一律只出脱敏值——前端拿不到原文也就不用担心日志/浏览器缓存泄密。
 */
public final class Masks {

    private Masks() {
    }

    /** 身份证：前 6 后 4，中间全遮；长度异常时只留首尾各 2 位 */
    public static String idCard(String plain) {
        if (plain == null || plain.isBlank()) {
            return null;
        }
        String v = plain.trim();
        if (v.length() >= 10) {
            return v.substring(0, 6) + "********" + v.substring(v.length() - 4);
        }
        return v.length() <= 4 ? "****" : v.substring(0, 2) + "***" + v.substring(v.length() - 2);
    }

    /** 手机：前 3 后 4 */
    public static String phone(String plain) {
        if (plain == null || plain.isBlank()) {
            return null;
        }
        String v = plain.trim();
        if (v.length() >= 7) {
            return v.substring(0, 3) + "****" + v.substring(v.length() - 4);
        }
        return "****";
    }
}
