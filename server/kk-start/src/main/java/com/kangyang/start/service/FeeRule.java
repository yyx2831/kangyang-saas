package com.kangyang.start.service;

import java.math.BigDecimal;
import java.util.Map;

/**
 * v5.60 演示价目（只有这三项，全部按月计）。
 *
 * 为什么价目写在代码里、不建价目表：现在没有任何一家机构给过价目，也没有「按房型/按班次/按项目」的
 * 收费合同；建一张 price_items 表只会得到一张空表。所以把三档数字与口径原文一起写在常量里，
 * 接口把 {@link #RULE} 原文回给界面——**口径写在界面上**，机构确认后换成表再改。
 */
public final class FeeRule {

    /** 床位费：护理床月费（演示固定） */
    public static final BigDecimal BED_FEE = new BigDecimal("1200.00");
    /** 餐饮费：三餐月包（演示固定） */
    public static final BigDecimal MEAL_FEE = new BigDecimal("900.00");

    /** 价目口径原文（界面「价目口径」一行直接显示这句，不藏在注释里） */
    public static final String RULE = "演示价目：床位费 1200 / 餐饮费 900 / 护理费按档案护理等级（能力完好 1200、半失能 1800、失能 2400、重度 3000、完全失能 3600、未评估 1500），全部按月计，项目演示口径，待机构确认";

    private static final Map<String, BigDecimal> CARE_FEE = Map.of(
            "能力完好", new BigDecimal("1200.00"),
            "半失能", new BigDecimal("1800.00"),
            "失能", new BigDecimal("2400.00"),
            "重度", new BigDecimal("3000.00"),
            "完全失能", new BigDecimal("3600.00"));

    private static final Map<String, String> CARE_ALIAS = Map.of(
            "自理", "能力完好", "完好", "能力完好",
            "轻度失能", "半失能", "轻度", "半失能",
            "中度失能", "失能", "中度", "失能",
            "重度失能", "重度");

    private FeeRule() {
    }

    /** 护理等级归一：档案里是自由文本（失能/半失能/空），这里只做展示与计价用的归并，不回写档案 */
    public static String normalize(String careLevel) {
        if (careLevel == null || careLevel.isBlank()) {
            return "未评估";
        }
        String t = careLevel.trim();
        String alias = CARE_ALIAS.get(t);
        if (alias != null) {
            return alias;
        }
        return CARE_FEE.containsKey(t) ? t : "未评估";
    }

    /** 护理费（未评估按 1500 兜底，界面上会写明「按未评估档」） */
    public static BigDecimal careFee(String careLevel) {
        return CARE_FEE.getOrDefault(normalize(careLevel), new BigDecimal("1500.00"));
    }

    /** 护理费这一项的说明文字 */
    public static String careRemark(String careLevel) {
        String t = normalize(careLevel);
        if ("未评估".equals(t)) {
            return "档案护理等级为空或无法归并，按「未评估」档 1500 计";
        }
        return "档案护理等级：" + t;
    }
}
