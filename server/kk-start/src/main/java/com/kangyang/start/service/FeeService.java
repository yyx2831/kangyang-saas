package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.BillItem;
import com.kangyang.start.entity.ElderlyProfile;
import com.kangyang.start.entity.FeeBill;
import com.kangyang.start.mapper.BillItemMapper;
import com.kangyang.start.mapper.FeeBillMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * v5.60（L2 结算的第一张纸）：按「一位老人 + 一个自然月」出账单。
 *
 * 三条口径写在代码里、也回给界面：
 * 1. 账单是**快照**：出账时把档案护理等级抄进 {@code careLevel}，之后改档案不回改已出的账单；
 * 2. 账期唯一：同一老人同一个 `YYYY-MM` 只有一张账单，重复生成直接返回既有那张（`repeat=true`，不报错）；
 * 3. 不给未来月份出账（`2026-13` 这种直接 400）：账单是「已经住过的这一个月」的钱。
 *
 * 为什么范围校验自己写一遍、不用 {@link ElderService#get}：那个方法里 {@code ensureInScope} 对
 * 「有 data.elder.manage 的账号」直接放行（历史口径），而账单是整个院区的钱，不能让院区管理员跨院区看别人的账。
 * 所以这里统一按 {@link DataScope#allows} 判，**不豁免权限点**。
 */
@Service
public class FeeService {

    private final FeeBillMapper feeBillMapper;
    private final BillItemMapper billItemMapper;
    private final ElderService elderService;
    private final DataScopeService scopeService;
    private final JdbcTemplate jdbc;

    public FeeService(FeeBillMapper feeBillMapper, BillItemMapper billItemMapper,
                      ElderService elderService, DataScopeService scopeService, JdbcTemplate jdbc) {
        this.feeBillMapper = feeBillMapper;
        this.billItemMapper = billItemMapper;
        this.elderService = elderService;
        this.scopeService = scopeService;
        this.jdbc = jdbc;
    }

    /** 该老人的全部账单（账期倒序，带明细与价目口径） */
    public List<FeeBill> listByElder(long elderId) {
        ElderlyProfile p = requireElderInScope(elderId);
        LambdaQueryWrapper<FeeBill> w = new LambdaQueryWrapper<FeeBill>()
                .eq(FeeBill::getElderId, elderId)
                .orderByDesc(FeeBill::getPeriod)
                .orderByDesc(FeeBill::getId);
        List<FeeBill> bills = feeBillMapper.selectList(w);
        fillItems(bills);
        if (bills.isEmpty()) {
            return bills;
        }
        return bills;
    }

    /** 单张账单（属于该老人；不属于就 404，不泄漏探测面） */
    public FeeBill getOfElder(long elderId, long billId) {
        requireElderInScope(elderId);
        FeeBill b = feeBillMapper.selectById(billId);
        if (b == null || b.getElderId() == null || b.getElderId() != elderId) {
            throw new BizException(ErrorCode.NOT_FOUND, "账单不存在：" + billId);
        }
        fillItems(List.of(b));
        return b;
    }

    /**
     * 生成某月账单（幂等：同老人同月已存在则原样返回）。
     *
     * @return {@code repeat=true} 表示这次没有新建、返回的是早就出过的那张
     */
    @Transactional
    public GenResult generate(long elderId, String rawPeriod) {
        ElderlyProfile p = requireElderInScope(elderId);
        YearMonth ym = parsePeriod(rawPeriod);
        YearMonth now = YearMonth.now();
        if (ym.isAfter(now)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "不能给未来的月份出账：" + ym + "（今天 " + now + "，账单是已经住过的那个月的钱）");
        }
        String status = p.getStatus();
        if (!"IN_CARE".equals(status)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "只有当前在住的老人才出月度账单：该档案状态是 " + (status == null ? "空" : status));
        }

        FeeBill existing = findOne(elderId, ym.toString());
        if (existing != null) {
            fillItems(List.of(existing));
            return new GenResult(existing, true);
        }

        FeeBill bill = new FeeBill();
        bill.setTenantId(TenantContext.requireTenantId());
        bill.setElderId(elderId);
        bill.setPeriod(ym.toString());
        bill.setPeriodStart(ym.atDay(1));
        bill.setPeriodEnd(ym.atEndOfMonth());
        bill.setBillNo("FY" + ym.toString().replace("-", "") + "-E" + elderId);
        bill.setCareLevel(p.getCareLevel());
        bill.setStatus("DRAFT");
        bill.setGeneratedBy(TenantContext.currentUserIdOrZero());
        bill.setNote("演示：按当前档案护理等级出账；账单是快照，改档案不回改已出账的账单");
        try {
            feeBillMapper.insert(bill);
        } catch (DuplicateKeyException dup) {
            // 并发：另一个请求刚插进去，按幂等语义返回那一张
            FeeBill again = findOne(elderId, ym.toString());
            if (again == null) {
                throw new BizException(ErrorCode.PARAM_INVALID, "账单编号重复：" + bill.getBillNo());
            }
            fillItems(List.of(again));
            return new GenResult(again, true);
        }

        List<BillItem> items = buildItems(bill);
        BigDecimal sum = BigDecimal.ZERO;
        for (BillItem it : items) {
            billItemMapper.insert(it);
            sum = sum.add(it.getAmount());
        }
        bill.setAmount(sum);
        feeBillMapper.updateById(bill);
        // 时间戳由库默认值写（DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3)），只 insert 不 select 就回 null，
        // 所以这里再读一次，把 created_at / generated_at 真实值带回界面
        FeeBill fresh = feeBillMapper.selectById(bill.getId());
        fillItems(List.of(fresh));
        return new GenResult(fresh, false);
    }

    // ---------------- v5.61 月度账目汇总（只读） ----------------

    /** 护理档固定顺序（与 FeeRule 的归并值一致；界面上也是这个次序） */
    private static final List<String> CARE_LEVEL_ORDER = List.of(
            "能力完好", "半失能", "失能", "重度", "完全失能", "未评估");

    /**
     * 某个月「已经出了多少账」：按院区 / 护理等级分组，与账单列表同一份范围判定（{@link DataScope#allows}）。
     *
     * 三条口径：
     * 1. **只读**：不算钱、不生成账单、不改任何状态；账期不传就按当前月；
     * 2. **范围一致**：SQL 只按账期捞本租户该月的账单，范围内由 Java 用 {@code DataScope} 过滤——
     *    不把范围塞进 SQL，是因为老人归属可能是「床位向上归到院区」，SQL 里再算一遍容易跟详情页算得不一样；
     * 3. **孤儿账单单独计数**：档案被逻辑删了但账还留着（{@code orphanBills}），它归哪个院区已无法判定，
     *    宁可不算进合计，也不猜一个院区塞进去（把别人的钱算进你的合计，比少数一张更糟）。
     *
     * 汇总金额是「已出账」，不是「已收账」：本版账单只有 DRAFT，所以这里只敢叫「已出账」。
     */
    public Summary summary(String rawPeriod) {
        long tid = TenantContext.requireTenantId();
        YearMonth ym = (rawPeriod == null || rawPeriod.isBlank()) ? YearMonth.now() : parsePeriod(rawPeriod);
        DataScope scope = scopeService.current();

        List<FeeBill> bills = feeBillMapper.selectList(new LambdaQueryWrapper<FeeBill>()
                .eq(FeeBill::getPeriod, ym.toString())
                .orderByAsc(FeeBill::getId));

        // 老人 → 院区归属：与详情/报表同一个 orgIdOf（org_id 优先，为空按当前床位推导）
        Map<Long, Long> orgOfElder = new HashMap<>();
        Set<Long> orphans = new HashSet<>();
        List<Long> elderIds = bills.stream().map(FeeBill::getElderId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        for (Long eid : elderIds) {
            try {
                orgOfElder.put(eid, elderService.orgIdOf(elderService.requireElder(eid)));
            } catch (BizException gone) {
                orphans.add(eid);
            }
        }

        Set<Long> eldersInScope = new HashSet<>();
        int billCount = 0;
        int orphanBills = 0;
        BigDecimal amount = BigDecimal.ZERO;
        Map<Long, Agg> byOrg = new HashMap<>();      // HashMap 允许一个 null key = 租户公共池
        Map<String, Agg> byLevel = new HashMap<>();

        for (FeeBill b : bills) {
            Long eid = b.getElderId();
            if (eid != null && orphans.contains(eid)) {
                orphanBills++;
                continue;
            }
            Long orgId = orgOfElder.get(eid);
            if (!scope.allows(orgId)) {
                continue;
            }
            BigDecimal amt = b.getAmount() == null ? BigDecimal.ZERO : b.getAmount();
            String level = FeeRule.normalize(b.getCareLevel());
            billCount++;
            amount = amount.add(amt);
            if (eid != null) {
                eldersInScope.add(eid);
            }
            byOrg.computeIfAbsent(orgId, k -> new Agg()).add(eid, amt);
            byLevel.computeIfAbsent(level, k -> new Agg()).add(eid, amt);
        }

        Map<Long, String> orgNames = orgNames(tid, byOrg.keySet().stream()
                .filter(Objects::nonNull).collect(Collectors.toList()));

        List<SummaryRow> orgRows = new ArrayList<>();
        for (Map.Entry<Long, Agg> e : byOrg.entrySet()) {
            Long orgId = e.getKey();
            String name = orgId == null ? "公共池（未指定院区）"
                    : orgNames.getOrDefault(orgId, "院区 #" + orgId);
            orgRows.add(new SummaryRow(orgId, name, e.getValue().elders.size(), e.getValue().bills,
                    e.getValue().amount.setScale(2, RoundingMode.HALF_UP)));
        }
        orgRows.sort(Comparator
                .comparing((SummaryRow r) -> r.orgId() == null)                  // 公共池排最后
                .thenComparing(SummaryRow::amount, Comparator.reverseOrder())); // 钱多的排前面

        List<LevelRow> levelRows = new ArrayList<>();
        for (String level : CARE_LEVEL_ORDER) {
            Agg a = byLevel.get(level);
            if (a != null) {
                levelRows.add(new LevelRow(level, a.elders.size(), a.bills, a.amount.setScale(2, RoundingMode.HALF_UP)));
            }
        }
        // 以后归并值若超出这六档，也不能静默丢掉：排在最后原样列出
        for (Map.Entry<String, Agg> e : byLevel.entrySet()) {
            if (!CARE_LEVEL_ORDER.contains(e.getKey())) {
                levelRows.add(new LevelRow(e.getKey(), e.getValue().elders.size(),
                        e.getValue().bills, e.getValue().amount.setScale(2, RoundingMode.HALF_UP)));
            }
        }

        return new Summary(ym.toString(), ym.atDay(1), ym.atEndOfMonth(),
                eldersInScope.size(), billCount, amount.setScale(2, RoundingMode.HALF_UP), orphanBills,
                "本版账单只有「草稿（DRAFT）」态：这里的金额是已出账，不是已收账（还没建收款）",
                "只统计你数据范围内的院区与老人，公共池一并计入；范围外的院区不会出现在这张表里",
                FeeRule.RULE,
                orgRows, levelRows,
                "想多出几个人的账，去「长者档案」逐人出账；这张表只读，不会帮你生成账单");
    }

    /** 一次查齐院区名（只查未删除的；查不到的行由调用方兜成「院区 #id」） */
    private Map<Long, String> orgNames(long tid, List<Long> orgIds) {
        Map<Long, String> names = new HashMap<>();
        if (orgIds.isEmpty()) {
            return names;
        }
        String ph = orgIds.stream().map(i -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[orgIds.size() + 1];
        args[0] = tid;
        for (int i = 0; i < orgIds.size(); i++) {
            args[i + 1] = orgIds.get(i);
        }
        for (Map<String, Object> r : jdbc.queryForList(
                "select id, name from organizations where tenant_id = ? and id in (" + ph + ") and deleted_at is null",
                args)) {
            Object id = r.get("id");
            Object name = r.get("name");
            if (id instanceof Number n) {
                names.put(n.longValue(), name == null ? null : name.toString());
            }
        }
        return names;
    }

    /** 一组聚合：老人去重数 + 账单张数 + 金额合计 */
    private static final class Agg {
        private final Set<Long> elders = new HashSet<>();
        private int bills;
        private BigDecimal amount = BigDecimal.ZERO;

        void add(Long elderId, BigDecimal amt) {
            if (elderId != null) {
                elders.add(elderId);
            }
            bills++;
            amount = amount.add(amt);
        }
    }

    /** 账单明细三项：床位费、护理费（按护理等级）、餐饮费 */
    private List<BillItem> buildItems(FeeBill bill) {
        List<BillItem> items = new ArrayList<>(3);
        items.add(item(bill, "BED", "床位费", FeeRule.BED_FEE, "护理床月费（演示固定）"));
        items.add(item(bill, "CARE", "护理费", FeeRule.careFee(bill.getCareLevel()), FeeRule.careRemark(bill.getCareLevel())));
        items.add(item(bill, "MEAL", "餐饮费", FeeRule.MEAL_FEE, "三餐月包（演示固定）"));
        return items;
    }

    private BillItem item(FeeBill bill, String code, String name, BigDecimal price, String remark) {
        BillItem it = new BillItem();
        it.setTenantId(bill.getTenantId());
        it.setBillId(bill.getId());
        it.setItemCode(code);
        it.setItemName(name);
        it.setUnit("月");
        it.setQuantity(BigDecimal.ONE);
        it.setUnitPrice(price);
        it.setAmount(price);
        it.setRemark(remark);
        return it;
    }

    private void fillItems(List<FeeBill> bills) {
        if (bills.isEmpty()) {
            return;
        }
        List<Long> ids = bills.stream().map(FeeBill::getId).collect(Collectors.toList());
        LambdaQueryWrapper<BillItem> w = new LambdaQueryWrapper<BillItem>()
                .in(BillItem::getBillId, ids)
                .orderByAsc(BillItem::getId);
        List<BillItem> all = billItemMapper.selectList(w);
        java.util.Map<Long, List<BillItem>> byBill = new java.util.HashMap<>();
        for (BillItem it : all) {
            byBill.computeIfAbsent(it.getBillId(), k -> new ArrayList<>()).add(it);
        }
        for (FeeBill b : bills) {
            b.setItems(byBill.getOrDefault(b.getId(), new ArrayList<>()));
            b.setPriceRule(FeeRule.RULE);
        }
    }

    private FeeBill findOne(long elderId, String period) {
        LambdaQueryWrapper<FeeBill> w = new LambdaQueryWrapper<FeeBill>()
                .eq(FeeBill::getElderId, elderId)
                .eq(FeeBill::getPeriod, period)
                .last("limit 1");
        return feeBillMapper.selectOne(w);
    }

    /** 档案必须在库、且在自己数据范围（不豁免任何权限点） */
    private ElderlyProfile requireElderInScope(long elderId) {
        ElderlyProfile p = elderService.requireElder(elderId);
        DataScope scope = scopeService.current();
        if (!scope.allows(elderService.orgIdOf(p))) {
            throw new BizException(ErrorCode.FORBIDDEN, "该长者档案属于其他院区，不在你的数据范围");
        }
        return p;
    }

    /** 账期只认 YYYY-MM，且必须是真实存在的月份 */
    private static YearMonth parsePeriod(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "period 不能为空，格式 YYYY-MM（如 2026-12）");
        }
        String t = raw.trim();
        if (!t.matches("\\d{4}-\\d{2}")) {
            throw new BizException(ErrorCode.PARAM_INVALID, "period 只认 YYYY-MM，收到：" + t);
        }
        try {
            return YearMonth.parse(t);
        } catch (Exception e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "不是有效的月份：" + t + "（月份 01–12）");
        }
    }

    /** 生成结果：账单 + 这次是不是「早就出过、原样还给你」 */
    public record GenResult(FeeBill bill, boolean repeat) {
    }

    /**
     * 月度账目汇总（v5.61，只读）。
     *
     * <p>{@code elderCount} 是「有账单的老人去重数」而不是档案总数：没出账的人不在这个月这张表里。
     * {@code byOrg} 与 {@code byCareLevel} 的老人数、张数、金额分别相加都等于合计——
     * 因为一张账单只属一位老人、只有一个护理等级快照。</p>
     */
    public record Summary(String period, LocalDate periodStart, LocalDate periodEnd,
                          int elderCount, int billCount, BigDecimal amount,
                          int orphanBills, String statusNote, String scopeNote, String priceRule,
                          List<SummaryRow> byOrg, List<LevelRow> byCareLevel, String hint) {
    }

    /** 一个院区的合计：{@code orgId} 为空 = 租户公共池 */
    public record SummaryRow(Long orgId, String orgName, int elders, int bills, BigDecimal amount) {
    }

    /** 一个护理档的合计（护理档是出账时的快照，已按 FeeRule 归并） */
    public record LevelRow(String careLevel, int elders, int bills, BigDecimal amount) {
    }
}
