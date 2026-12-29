package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kangyang.core.audit.AuditTrail;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.ElderlyProfile;
import com.kangyang.start.entity.FeeBill;
import com.kangyang.start.entity.Payment;
import com.kangyang.start.mapper.FeeBillMapper;
import com.kangyang.start.mapper.PaymentMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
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
 * 收款流水（v5.80 / V15，方案 §4.92 的 vB）。
 *
 * <p>四件事写死在这里，别的地方不再判：</p>
 * <ol>
 *   <li><b>只有已出账（ISSUED）的账单能收钱</b>。草稿还没对外承诺，收什么；作废的要重出下一版；结清的不必再收。</li>
 *   <li><b>不许超收</b>：{@code 已收 + 本次 <= 应收}，超了 400，消息里带「已收／应收／本次」三个数，让人自己看差在哪。</li>
 *   <li><b>钱够了账单才变 SETTLED</b>——由收款动作自己推，不另开结算入口（两个入口迟早打架）。冲回一笔钱、金额掉回应收之下，账单退回 ISSUED，但 {@code issuedAt} 不改写（出账这件事真的发生过）。</li>
 *   <li><b>「有效收款」不是 {@code sum(amount)}</b>：是 {@code status=RECORDED 且 reversal_of 为空} 的金额之和。冲回单是负数凭证，不进余额计算——否则「冲回一笔 + 重收一笔」会自己抵成 0。</li>
 *   <li><b>退款（v7.3）是第五种账</b>：{@code status=RECORDED、reversal_of 为空、amount < 0}。它与「冲回」不是一件事——冲回是「这笔收错了」（原单置 REVERSED、负数单指向原单）；退款是「收多了要退给家属」（原收款单原样保留、另记一条负数）。两者都进「已收」的净额（{@code receivedOf} 的 SQL 天然含负数），所以退完多收会自动归零、账龄里的 {@code overpaid} 自己消失。</li>
 * </ol>
 *
 * <p>并发：同一账单的收钱/冲回都先 {@code select … for update} 锁住账单行——「已收多少 → 够不够 SETTLED」这条判断必须串行，
 * 否则两笔并发收款各看各的旧余额，合起来就超收了。</p>
 */
@Service
public class PaymentService {

    /** 允许的收款方式；要加就走迁移 + 契约，不在代码里偷偷放宽 */
    private static final List<String> METHODS = List.of("CASH", "BANK", "WECHAT", "ALIPAY", "OTHER");

    private final PaymentMapper paymentMapper;
    private final FeeBillMapper feeBillMapper;
    private final FeeService feeService;
    private final ElderService elderService;
    private final DataScopeService scopeService;
    private final JdbcTemplate jdbc;
    /** v7.16：批量路径逐张补 payment.refund 审计（内部调 refund 不过切面代理，注解不会触发） */
    private final AuditTrail auditTrail;

    public PaymentService(PaymentMapper paymentMapper, FeeBillMapper feeBillMapper,
                          FeeService feeService, ElderService elderService, DataScopeService scopeService,
                          JdbcTemplate jdbc, AuditTrail auditTrail) {
        this.paymentMapper = paymentMapper;
        this.feeBillMapper = feeBillMapper;
        this.feeService = feeService;
        this.elderService = elderService;
        this.scopeService = scopeService;
        this.jdbc = jdbc;
        this.auditTrail = auditTrail;
    }

    /** 某张账单的收款流水（含冲回单，按记账先后正序；界面照原样展示，别替人合并） */
    public List<Payment> list(long elderId, long billId) {
        FeeBill bill = feeService.getOfElder(elderId, billId);
        return paymentMapper.selectList(new LambdaQueryWrapper<Payment>()
                .eq(Payment::getBillId, bill.getId())
                .orderByAsc(Payment::getId));
    }

    /** 流水可分页区间的总上限（v7.10）：明细按 {@code pageSize} 一页一页拿，合计仍按全量算 */
    private static final int FLOW_LIMIT = 2000;

    /** 收款流水分页默认每页条数（v7.10，与退款台账同一套默认值） */
    private static final int DEFAULT_FLOW_PAGE = 200;

    /** 收款流水分页每页上限（v7.10）：再多就该缩窄账期或院区，而不是让人翻一个几千行的页面 */
    private static final int MAX_FLOW_PAGE = 500;

    /** CSV 里的时间只用「到分钟」——秒对账没用，反而让两遍导出对不上 */
    private static final DateTimeFormatter FLOW_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /**
     * 收款流水（v5.83）：某账期、某个院区（可选）的全部收款记录，含被冲回的原单与负数冲回单。
     *
     * <p><b>一张单三种样子，这里都列出来、不替人合并</b>：{@code 有效收款}（RECORDED 且不是冲回单）、
     * {@code 已冲回}（原单，status=REVERSED，钱已经退回、不再算已收）、{@code 冲回单}（reversal_of 指向原单的负数凭证）。
     * 「已收」= 有效收款合计，与 {@code FeeService.Summary#receivedAmount} 同一判据（RECORDED 且 reversal_of 为空），
     * 所以「汇总里的已收」和「这张流水算出来的已收」必须相等——对不上就是某处改了口径。
     * <b>不许再写「净收 = 有效收款 − 冲回单」</b>：被冲回的原单早已退出有效收款，再减一次冲回单＝同一笔退款减两遍。</p>
     *
     * <p>孤儿账单（档案已删、账还在）上的有效收款<b>单列</b>（{@code orphanCount}/{@code orphanAmount}），
     * 钱不进任何合计：与汇总同一口径，否则两边永远差出那几张账。范围判定与账单一致，走 {@link DataScope#allows}，
     * 不豁免权限点。</p>
     */
    public Flow flow(String rawPeriod, Long orgFilter) {
        return flow(rawPeriod, orgFilter, null, null, null);
    }

    /**
     * 收款流水（v7.10 分页）：{@code page} 从 1 开始、{@code pageSize} 默认 200、最大 500。
     *
     * <p>分页只裁 {@code list}——各类合计、孤儿、按院区／按方式分桶一律按全量算：翻到第 2 页时
     * 「已收」不能悄悄变成「本页已收」。页数越过末尾返回空表 + {@code hasMore=false}，不报 400
     * （与「不存在的账期回 200 + 0 笔」同一个脾气）。</p>
     *
     * @param rawPage     第几页（从 1 开始，空 = 1）
     * @param rawPageSize 每页条数（默认 200、最大 500；越界 400）
     */
    public Flow flow(String rawPeriod, Long orgFilter, Integer rawPage, Integer rawPageSize) {
        return flow(rawPeriod, orgFilter, rawPage, rawPageSize, null);
    }

    /**
     * 收款流水（v7.12 按经手人筛）：{@code operator} 精确匹配经手人；传 {@code __none__} 只看「没记操作人」的单。
     *
     * <p>与退款台账（v7.11）同一套口径：筛选在范围判定之后、统计之前做——筛完的合计与分桶就是「这部分流水」的全量，
     * 不是「全账期合计里挑几行」。{@code byOperator} 只算有效收款（与 {@code byOrg}／{@code byMethod} 同源），
     * 各桶相加必须等于 {@code recordedAmount}。</p>
     */
    public Flow flow(String rawPeriod, Long orgFilter, Integer rawPage, Integer rawPageSize, String rawOperator) {
        int page = rawPage == null ? 1 : rawPage;
        if (page < 1) {
            throw new BizException(ErrorCode.PARAM_INVALID, "页码从 1 开始：page=" + page);
        }
        int pageSize = rawPageSize == null ? DEFAULT_FLOW_PAGE : rawPageSize;
        if (pageSize < 1 || pageSize > MAX_FLOW_PAGE) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "每页条数要在 1–" + MAX_FLOW_PAGE + " 之间：pageSize=" + pageSize);
        }
        Flow full = buildFlow(rawPeriod, orgFilter, rawOperator);
        int visible = full.list().size();
        long off = (long) (page - 1) * pageSize;
        List<FlowRow> pageList = off >= visible
                ? new ArrayList<>()
                : new ArrayList<>(full.list().subList((int) off, (int) Math.min(off + pageSize, visible)));
        return new Flow(full.period(), full.periodStart(), full.periodEnd(), full.operator(), full.rows(),
                full.truncated(), page, pageSize, off + pageSize < visible,
                full.recordedCount(), full.recordedAmount(),
                full.reversedCount(), full.reversedAmount(),
                full.reversalCount(), full.reversalAmount(),
                full.refundCount(), full.refundAmount(), full.receivedAmount(),
                full.orphanCount(), full.orphanAmount(), full.byOrg(), full.byOperator(),
                full.byMethod(), pageList,
                full.statusNote(), full.hint());
    }

    /**
     * 收款流水的全量计算（v7.10 抽出、v7.12 加经手人筛选）：明细最多 {@code FLOW_LIMIT} 行，其余合计按全量；
     * 分页与导出共用。{@code rawOperator} 为空 = 不筛；{@code __none__} = 只看没记操作人的单。
     */
    private Flow buildFlow(String rawPeriod, Long orgFilter, String rawOperator) {
        long tid = TenantContext.requireTenantId();
        String period = feeService.normalizePeriod(rawPeriod);
        YearMonth ym = YearMonth.parse(period);
        DataScope scope = scopeService.current();
        String operatorFilter = rawOperator == null || rawOperator.isBlank() ? null : rawOperator.trim();

        List<FeeBill> bills = feeBillMapper.selectList(new LambdaQueryWrapper<FeeBill>()
                .eq(FeeBill::getPeriod, period)
                .orderByAsc(FeeBill::getId));

        Map<Long, FeeBill> billOf = new HashMap<>();
        Map<Long, ElderlyProfile> elderOf = new HashMap<>();
        Map<Long, Long> orgOfElder = new HashMap<>();
        Set<Long> orphans = new HashSet<>();
        List<Long> orgIds = new ArrayList<>();
        for (FeeBill b : bills) {
            billOf.put(b.getId(), b);
            Long eid = b.getElderId();
            if (eid == null || elderOf.containsKey(eid) || orphans.contains(eid)) {
                continue;
            }
            try {
                ElderlyProfile p = elderService.requireElder(eid);
                elderOf.put(eid, p);
                Long org = elderService.orgIdOf(p);
                orgOfElder.put(eid, org);
                if (org != null) {
                    orgIds.add(org);
                }
            } catch (BizException gone) {
                orphans.add(eid);
            }
        }
        Map<Long, String> orgNames = feeService.orgNamesFor(orgIds);

        List<Long> ids = bills.stream().map(FeeBill::getId).filter(Objects::nonNull)
                .distinct().collect(Collectors.toList());
        List<Payment> pays = ids.isEmpty() ? new ArrayList<>()
                : paymentMapper.selectList(new LambdaQueryWrapper<Payment>()
                .in(Payment::getBillId, ids)
                .orderByDesc(Payment::getPaidAt)
                .orderByDesc(Payment::getId));

        int rows = 0;
        int recCount = 0;
        int refundCount = 0;
        int revCount = 0;
        int revlCount = 0;
        int orphanCount = 0;
        BigDecimal recAmt = BigDecimal.ZERO;
        BigDecimal refundAmt = BigDecimal.ZERO;
        BigDecimal revAmt = BigDecimal.ZERO;
        BigDecimal revlAmt = BigDecimal.ZERO;
        BigDecimal orphanAmt = BigDecimal.ZERO;
        boolean truncated = false;
        Map<String, int[]> methodCount = new HashMap<>();
        Map<String, BigDecimal> methodAmt = new HashMap<>();
        Map<Long, int[]> orgCount = new HashMap<>();      // HashMap 允许一个 null key = 租户公共池
        Map<Long, BigDecimal> orgAmt = new HashMap<>();
        Map<String, int[]> opCount = new HashMap<>();     // v7.12：只统计有效收款，空串 = 没记操作人
        Map<String, BigDecimal> opAmt = new HashMap<>();
        List<FlowRow> list = new ArrayList<>();

        for (Payment p : pays) {
            FeeBill b = billOf.get(p.getBillId());
            if (b == null) {
                continue;
            }
            Long eid = b.getElderId();
            boolean orphan = eid != null && orphans.contains(eid);
            Long org = orphan ? null : orgOfElder.get(eid);
            if (orphan) {
                if (!scope.allows(null)) {
                    continue;          // 院区账号看不到孤儿账单上的钱（归属判不了，不猜院区）
                }
            } else {
                if (orgFilter != null && !Objects.equals(orgFilter, org)) {
                    continue;
                }
                if (!scope.allows(org)) {
                    continue;
                }
            }

            String operatorName = p.getOperatorName() == null ? "" : p.getOperatorName();
            if (operatorFilter != null) {
                boolean wantNone = NONE_OPERATOR.equals(operatorFilter);
                if (wantNone ? !operatorName.isEmpty() : !operatorFilter.equals(operatorName)) {
                    continue;      // v7.12：按经手人筛，筛完的合计就是这部分的全量
                }
            }

            BigDecimal amt = money(p.getAmount());
            // v7.3：负数、且 reversal_of 为空 = 退款（多收退给家属）；有 reversal_of 的负数单仍是「冲回单」
            String kind = p.getReversalOf() != null ? "冲回单"
                    : ("REVERSED".equals(p.getStatus()) ? "已冲回"
                    : (amt.compareTo(BigDecimal.ZERO) < 0 ? "退款" : "有效收款"));
            ElderlyProfile e = eid == null ? null : elderOf.get(eid);
            String orgName = orphan ? "档案已删（孤儿账单）"
                    : (org == null ? "公共池（未指定院区）" : orgNames.getOrDefault(org, "院区 #" + org));

            rows++;
            if (rows <= FLOW_LIMIT) {
                list.add(new FlowRow(p.getId(), b.getId(), b.getBillNo(), b.getPeriod(), eid,
                        e == null ? null : e.getName(), e == null ? null : e.getElderNo(), org, orgName,
                        amt, p.getMethod(), p.getVoucherNo(), p.getPaidAt(), p.getOperatorName(), kind,
                        p.getReversalOf(), p.getReversedAt(), p.getNote()));
            } else {
                truncated = true;
            }

            if ("有效收款".equals(kind)) {
                if (orphan) {
                    orphanCount++;
                    orphanAmt = orphanAmt.add(amt);
                } else {
                    recCount++;
                    recAmt = recAmt.add(amt);
                    methodCount.computeIfAbsent(p.getMethod(), k -> new int[1])[0]++;
                    methodAmt.merge(p.getMethod(), amt, BigDecimal::add);
                    orgCount.computeIfAbsent(org, k -> new int[1])[0]++;
                    orgAmt.merge(org, amt, BigDecimal::add);
                    opCount.computeIfAbsent(operatorName, k -> new int[1])[0]++;      // v7.12：与 byOrg／byMethod 同源
                    opAmt.merge(operatorName, amt, BigDecimal::add);
                }
            } else if ("已冲回".equals(kind)) {
                if (!orphan) {
                    revCount++;
                    revAmt = revAmt.add(amt);
                }
            } else if ("退款".equals(kind)) {
                if (!orphan) {
                    refundCount++;
                    refundAmt = refundAmt.add(amt.abs());
                }
            } else {
                if (!orphan) {
                    revlCount++;
                    revlAmt = revlAmt.add(amt.abs());
                }
            }
        }

        List<MethodRow> byMethod = new ArrayList<>();
        for (Map.Entry<String, int[]> m : methodCount.entrySet()) {
            byMethod.add(new MethodRow(m.getKey(), m.getValue()[0],
                    methodAmt.getOrDefault(m.getKey(), BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)));
        }
        byMethod.sort(Comparator.comparing(MethodRow::amount, Comparator.reverseOrder())
                .thenComparing(MethodRow::method));

        List<OrgRow> byOrg = new ArrayList<>();
        for (Map.Entry<Long, int[]> m : orgCount.entrySet()) {
            Long orgId = m.getKey();
            String name = orgId == null ? "公共池（未指定院区）"
                    : orgNames.getOrDefault(orgId, "院区 #" + orgId);
            byOrg.add(new OrgRow(orgId, name, m.getValue()[0],
                    orgAmt.getOrDefault(orgId, BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)));
        }
        // 与汇总 byOrg 同一套排法：公共池最后，其余按金额倒序；同额按名称定序，免得每刷一次换个顺序
        byOrg.sort(Comparator.comparing((OrgRow r) -> r.orgId() == null)
                .thenComparing(OrgRow::amount, Comparator.reverseOrder())
                .thenComparing(OrgRow::orgName));

        // 按经手人（v7.12）：谁收的钱要查得到。只算有效收款（与 byOrg／byMethod 同源）；
        // 没记操作人的那一桶（历史接口直调）排最后，不冒充某个真人
        List<OperatorRow> byOperator = new ArrayList<>();
        for (Map.Entry<String, int[]> m : opCount.entrySet()) {
            byOperator.add(new OperatorRow(m.getKey().isEmpty() ? null : m.getKey(), m.getValue()[0],
                    opAmt.getOrDefault(m.getKey(), BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)));
        }
        byOperator.sort(Comparator.comparing((OperatorRow r) -> r.operator() == null)
                .thenComparing(OperatorRow::amount, Comparator.reverseOrder())
                .thenComparing(r -> r.operator() == null ? "" : r.operator()));

        return new Flow(period, ym.atDay(1), ym.atEndOfMonth(), operatorFilter, rows, truncated,
                1, FLOW_LIMIT, false,
                recCount, recAmt.setScale(2, RoundingMode.HALF_UP),
                revCount, revAmt.setScale(2, RoundingMode.HALF_UP),
                revlCount, revlAmt.setScale(2, RoundingMode.HALF_UP),
                refundCount, refundAmt.setScale(2, RoundingMode.HALF_UP),
                recAmt.subtract(refundAmt).setScale(2, RoundingMode.HALF_UP),
                orphanCount, orphanAmt.setScale(2, RoundingMode.HALF_UP), byOrg, byOperator, byMethod, list,
                "一张单三种样子：有效收款 = 还没被冲回的钱，只有它算已收；已冲回 = 被冲回的原单（钱已退回，不再算已收）；"
                        + "冲回单 = 负数凭证，它把原单置成「已冲回」，自己不参与已收的计算——所以「已收」只加有效收款，"
                        + "和汇总里的「已收」是同一个判据（RECORDED 且不是冲回单）。想让两处对不上账，最简单的办法就是"
                        + "在这里再减一次冲回单金额。退款单（v7.3，负数且不是冲回单）是「收多了退给家属」，它进「已收（净额）」但不进「有效收款」，也不进按院区／按方式合计——所以净额 = 有效收款 − 退款，只有净额与汇总的「已收」相等。孤儿账单（档案已删）上的有效收款单列，钱不进任何合计——对不上账先看这一栏",
                "这张表只读；收钱和冲回都在「长者档案」的账单里操作，钱到账才算结清");
    }

    /**
     * 收款流水导出 CSV（v5.83）：与 {@link #flow} 同一份计算（直接复用，不另写聚合）。
     *
     * <p>金额两位小数、不加千分位（带千分位 Excel 会当文本、求和全变 0）；表头区把口径与孤儿口径带进文件，
     * 因为文件离开页面就没人提醒了。BOM 由控制层加。</p>
     */
    public FeeService.CsvSheet flowCsv(String rawPeriod, Long orgFilter, String rawOperator) {
        Flow f = buildFlow(rawPeriod, orgFilter, rawOperator);   // v7.12：直接取全量，导出不受 pageSize 影响
        StringBuilder sb = new StringBuilder();
        sb.append("账期,").append(f.period()).append('\n');
        sb.append("账期起止,").append(f.periodStart()).append(" ~ ").append(f.periodEnd()).append('\n');
        if (f.operator() != null) {
            sb.append("筛选：经手人,").append(NONE_OPERATOR.equals(f.operator()) ? "未记录（接口直调）" : f.operator())
                    .append('\n');
        }
        sb.append("已收（有效收款合计）,").append(f.recordedCount()).append(" 笔 / ")
                .append(f.recordedAmount().toPlainString()).append(" 元\n");
        sb.append("已冲回,").append(f.reversedCount()).append(" 笔 / ")
                .append(f.reversedAmount().toPlainString()).append(" 元\n");
        sb.append("冲回单,").append(f.reversalCount()).append(" 笔 / ")
                .append(f.reversalAmount().toPlainString()).append(" 元\n");
        sb.append("退款（多收退给家属）,").append(f.refundCount()).append(" 笔 / ")
                .append(f.refundAmount().toPlainString()).append(" 元\n");
        sb.append("已收（净额，与汇总一致）,").append(f.receivedAmount().toPlainString()).append(" 元\n");
        sb.append("口径,").append(csvCell("已收只加有效收款（RECORDED 且不是冲回单），与汇总同一判据；"
                + "被冲回的原单与负数冲回单都不进已收")).append('\n');
        sb.append("孤儿收款,").append(f.orphanCount()).append(" 笔 / ")
                .append(f.orphanAmount().toPlainString()).append(" 元（不进任何合计）\n");
        sb.append("按院区合计（只算有效收款）：\n");
        for (OrgRow r : f.byOrg()) {
            sb.append(csvCell(r.orgName())).append(',').append(r.count()).append(" 笔 / ")
                    .append(r.amount().toPlainString()).append(" 元\n");
        }
        sb.append("按经手人合计（只算有效收款）：\n");
        for (OperatorRow o : f.byOperator()) {
            sb.append(csvCell(o.operator() == null ? "未记录（接口直调）" : o.operator())).append(',')
                    .append(o.count()).append(" 笔 / ")
                    .append(o.amount().toPlainString()).append(" 元\n");
        }
        sb.append('\n');
        sb.append("收款ID,账单号,老人,档案号,院区,金额,状态,方式,回单号,收款时间,操作人,冲回指向,备注\n");
        int rows = 0;
        for (FlowRow r : f.list()) {
            sb.append(r.id()).append(',').append(csvCell(r.billNo())).append(',').append(csvCell(r.elderName()))
                    .append(',').append(csvCell(r.elderNo())).append(',').append(csvCell(r.orgName())).append(',')
                    .append(r.amount().toPlainString()).append(',').append(csvCell(r.kind())).append(',')
                    .append(csvCell(r.method())).append(',').append(csvCell(r.voucherNo())).append(',')
                    .append(r.paidAt() == null ? "" : FLOW_TS.format(r.paidAt())).append(',')
                    .append(csvCell(r.operatorName())).append(',')
                    .append(r.reversalOf() == null ? "" : ("#" + r.reversalOf())).append(',')
                    .append(csvCell(r.note())).append('\n');
            rows++;
        }
        sb.append('\n');
        sb.append("注,").append(csvCell(f.statusNote())).append('\n');
        sb.append("提示,").append(csvCell(f.hint())).append('\n');
        String ym = f.period().replace("-", "");
        String org = orgFilter == null ? "" : "-org" + orgFilter;
        return new FeeService.CsvSheet(sb.toString(), rows, "bill-payments-" + ym + org + ".csv");
    }

    /**
     * 退款台账一次最多列这么多行（同 {@link #FLOW_LIMIT}：再多就缩窄账期或日期）；
     * v7.9 起它是「可分页区间的总上限」，明细本身按 {@code pageSize} 一页一页拿
     */
    private static final int REFUND_LIMIT = 2000;

    /** 退款台账默认每页条数（v7.9） */
    private static final int DEFAULT_REFUND_PAGE = 200;

    /** 退款台账每页上限（v7.9）：超了 400——再多就缩窄账期，别让一个 GET 拖出几万行 */
    private static final int MAX_REFUND_PAGE = 500;

    /** 按经手人筛选时表示「没记操作人」的那一桶（v7.11）：用固定串，不用空串——空串会被当成「不筛」 */
    private static final String NONE_OPERATOR = "__none__";

    /**
     * 退款台账（v7.4）：把「退出去的钱」单独列成一张表，每行带上原账单的应收、当前净收、累计已退、剩余多收。
     *
     * <p><b>为什么不能只靠收款流水</b>：流水按账期组织，一行只讲一张单这一次的金额与形态；
     * 会计问的是「这张单退了几次、一共退了多少、还剩多少多收」——这要在退款单旁边直接给出。
     * 而且流水里的 {@code byOrg}/{@code byMethod} 只算有效收款，退款永远不出现在任何分组合计里，
     * 「这个月退出去多少钱」在流水里得自己一行行加。</p>
     *
     * <p><b>金额一律正数</b>：账上退款单是负数（它要减已收），台账按正数展示，报表口径与人对账习惯一致；
     * 含负数的地方面板里写死 {@code -amount}，别让同一个数在不同地方一次正一次负。</p>
     *
     * <p>范围与 {@code /payments} 同一套：按老人所属院区判 {@link DataScope#allows}，不豁免权限点；
     * 档案已删（孤儿账单）上的退款单列归 {@code orphanCount}、不进任何合计（归属判不了，不猜院区）。</p>
     *
     * @param rawPeriod 账期（{@code YYYY-MM}，空 = 全部账期）；按<b>账单账期</b>过滤，不是按退款发生时间
     * @param orgFilter 院区（空 = 全部院区，含公共池）
     * @param fromRaw   {@code yyyy-MM-dd}，按<b>退款发生时间</b>下界（含当天）
     * @param toRaw     {@code yyyy-MM-dd}，按退款发生时间上界（含当天）
     */
    public RefundLedger refundLedger(String rawPeriod, Long orgFilter, String fromRaw, String toRaw) {
        return refundLedger(rawPeriod, orgFilter, fromRaw, toRaw, null, null, null);
    }

    /**
     * 退款台账（v7.9 分页）：{@code page} 从 1 开始、{@code pageSize} 默认 200、最大 500。
     *
     * <p>分页只裁 {@code list}——退款合计、孤儿、三个分桶（按院区／按经手人／按方式）一律按全量算：
     * 翻到第 3 页时「退款合计」不能悄悄变成「本页合计」。页数越过末尾返回空表 + {@code hasMore=false}，
     * 不报 400（与「不存在的账期回 200 + 0 笔」同一个脾气）。</p>
     */
    public RefundLedger refundLedger(String rawPeriod, Long orgFilter, String fromRaw, String toRaw,
                                     Integer rawPage, Integer rawPageSize) {
        return refundLedger(rawPeriod, orgFilter, fromRaw, toRaw, rawPage, rawPageSize, null);
    }

    /**
     * 退款台账（v7.11 按经手人筛选）：{@code operator} 精确匹配经手人；传 {@code __none__} 只看「没记操作人」的单。
     *
     * <p>筛选在范围判定之后、统计之前做——筛完的合计与分桶就是「这部分退款」的全量，不是「全租户合计里挑几行」：
     * 若合计不跟着筛，点一次「张护士」会看到总额没变，读的人第一反应是筛选没生效。</p>
     */
    public RefundLedger refundLedger(String rawPeriod, Long orgFilter, String fromRaw, String toRaw,
                                     Integer rawPage, Integer rawPageSize, String rawOperator) {
        int page = rawPage == null ? 1 : rawPage;
        if (page < 1) {
            throw new BizException(ErrorCode.PARAM_INVALID, "页码从 1 开始：page=" + page);
        }
        int pageSize = rawPageSize == null ? DEFAULT_REFUND_PAGE : rawPageSize;
        if (pageSize < 1 || pageSize > MAX_REFUND_PAGE) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "每页条数要在 1–" + MAX_REFUND_PAGE + " 之间：pageSize=" + pageSize);
        }
        RefundLedger full = buildRefundLedger(rawPeriod, orgFilter, fromRaw, toRaw, rawOperator);
        int visible = full.list().size();
        long off = (long) (page - 1) * pageSize;
        List<RefundRow> pageList = off >= visible
                ? new ArrayList<>()
                : new ArrayList<>(full.list().subList((int) off, (int) Math.min(off + pageSize, visible)));
        return new RefundLedger(full.period(), full.from(), full.to(), full.operator(), full.rows(), full.truncated(),
                page, pageSize, off + pageSize < visible,
                full.refundCount(), full.refundAmount(), full.orphanCount(), full.orphanAmount(),
                full.byOrg(), full.byOperator(), full.byMethod(), pageList,
                full.statusNote(), full.hint());
    }

    /**
     * 退款台账的全量计算（v7.9 抽出、v7.11 加经手人筛选）：明细最多 {@code REFUND_LIMIT} 行，其余合计按全量；
     * 分页与导出共用。{@code rawOperator} 为空 = 不筛；{@code __none__} = 只看没记操作人的单。
     */
    private RefundLedger buildRefundLedger(String rawPeriod, Long orgFilter, String fromRaw, String toRaw,
                                           String rawOperator) {
        long tid = TenantContext.requireTenantId();
        String period = rawPeriod == null || rawPeriod.isBlank() ? null : feeService.normalizePeriod(rawPeriod);
        LocalDate from = parseDay(fromRaw, "起始日期");
        LocalDate to = parseDay(toRaw, "结束日期");
        if (from != null && to != null && from.isAfter(to)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "起始日期不能晚于结束日期：from=" + from + "，to=" + to);
        }
        String operatorFilter = rawOperator == null || rawOperator.isBlank() ? null : rawOperator.trim();
        DataScope scope = scopeService.current();

        LambdaQueryWrapper<Payment> q = new LambdaQueryWrapper<Payment>()
                .eq(Payment::getStatus, "RECORDED")
                .isNull(Payment::getReversalOf)
                .lt(Payment::getAmount, BigDecimal.ZERO)
                .orderByDesc(Payment::getPaidAt)
                .orderByDesc(Payment::getId);
        if (from != null) {
            q.ge(Payment::getPaidAt, from.atStartOfDay());
        }
        if (to != null) {
            q.lt(Payment::getPaidAt, to.plusDays(1).atStartOfDay());
        }
        List<Payment> refunds = paymentMapper.selectList(q);

        Set<Long> billIds = refunds.stream().map(Payment::getBillId).filter(Objects::nonNull)
                .collect(Collectors.toCollection(HashSet::new));
        List<FeeBill> bills = billIds.isEmpty() ? new ArrayList<>() : feeBillMapper.selectBatchIds(billIds);
        Map<Long, FeeBill> billOf = new HashMap<>();
        for (FeeBill b : bills) {
            if (period != null && !period.equals(b.getPeriod())) {
                continue;
            }
            billOf.put(b.getId(), b);
        }

        Map<Long, ElderlyProfile> elderOf = new HashMap<>();
        Map<Long, Long> orgOfElder = new HashMap<>();
        Set<Long> orphans = new HashSet<>();
        List<Long> orgIds = new ArrayList<>();
        for (FeeBill b : billOf.values()) {
            Long eid = b.getElderId();
            if (eid == null || elderOf.containsKey(eid) || orphans.contains(eid)) {
                continue;
            }
            try {
                ElderlyProfile p = elderService.requireElder(eid);
                elderOf.put(eid, p);
                Long org = elderService.orgIdOf(p);
                orgOfElder.put(eid, org);
                if (org != null) {
                    orgIds.add(org);
                }
            } catch (BizException gone) {
                orphans.add(eid);
            }
        }
        Map<Long, String> orgNames = feeService.orgNamesFor(orgIds);
        Map<Long, BigDecimal[]> agg = netAndRefundByBill(tid, billOf.keySet());

        int rows = 0;
        int count = 0;
        int orphanCount = 0;
        BigDecimal amount = BigDecimal.ZERO;
        BigDecimal orphanAmount = BigDecimal.ZERO;
        boolean truncated = false;
        Map<Long, int[]> orgCount = new HashMap<>();
        Map<Long, BigDecimal> orgAmount = new HashMap<>();
        Map<String, int[]> methodCount = new HashMap<>();
        Map<String, BigDecimal> methodAmount = new HashMap<>();
        Map<String, int[]> operatorCount = new HashMap<>();
        Map<String, BigDecimal> operatorAmount = new HashMap<>();
        List<RefundRow> list = new ArrayList<>();

        for (Payment p : refunds) {
            FeeBill b = billOf.get(p.getBillId());
            if (b == null) {
                continue;
            }
            Long eid = b.getElderId();
            boolean orphan = eid != null && orphans.contains(eid);
            Long org = orphan ? null : orgOfElder.get(eid);
            if (orphan) {
                if (!scope.allows(null)) {
                    continue;
                }
            } else {
                if (orgFilter != null && !Objects.equals(orgFilter, org)) {
                    continue;
                }
                if (!scope.allows(org)) {
                    continue;
                }
            }

            String operatorName = p.getOperatorName() == null ? "" : p.getOperatorName();
            if (operatorFilter != null) {
                boolean wantNone = NONE_OPERATOR.equals(operatorFilter);
                if (wantNone ? !operatorName.isEmpty() : !operatorFilter.equals(operatorName)) {
                    continue;      // v7.11：按经手人筛，筛完的合计就是这部分的全量
                }
            }
            BigDecimal amt = money(p.getAmount()).abs();
            BigDecimal[] a = agg.getOrDefault(b.getId(), new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
            BigDecimal netPaid = money(a[0]);
            BigDecimal refunded = money(a[1]);
            BigDecimal due = money(b.getAmount());
            BigDecimal overpaid = netPaid.subtract(due);
            if (overpaid.compareTo(BigDecimal.ZERO) < 0) {
                overpaid = BigDecimal.ZERO;
            }
            ElderlyProfile e = eid == null ? null : elderOf.get(eid);
            String orgName = orphan ? "档案已删（孤儿账单）"
                    : (org == null ? "公共池（未指定院区）" : orgNames.getOrDefault(org, "院区 #" + org));

            rows++;
            if (rows <= REFUND_LIMIT) {
                list.add(new RefundRow(p.getId(), b.getId(), b.getBillNo(), b.getPeriod(), eid,
                        e == null ? null : e.getName(), e == null ? null : e.getElderNo(), org, orgName,
                        amt, p.getMethod(), p.getVoucherNo(), p.getPaidAt(), p.getOperatorName(), p.getNote(),
                        due, netPaid, refunded, overpaid, b.getStatus()));
            } else {
                truncated = true;
            }

            if (orphan) {
                orphanCount++;
                orphanAmount = orphanAmount.add(amt);
            } else {
                count++;
                amount = amount.add(amt);
                methodCount.computeIfAbsent(p.getMethod(), k -> new int[1])[0]++;
                methodAmount.merge(p.getMethod(), amt, BigDecimal::add);
                operatorCount.computeIfAbsent(operatorName, k -> new int[1])[0]++;
                operatorAmount.merge(operatorName, amt, BigDecimal::add);
                orgCount.computeIfAbsent(org, k -> new int[1])[0]++;
                orgAmount.merge(org, amt, BigDecimal::add);
            }
        }

        List<MethodRow> byMethod = new ArrayList<>();
        for (Map.Entry<String, int[]> m : methodCount.entrySet()) {
            byMethod.add(new MethodRow(m.getKey(), m.getValue()[0],
                    methodAmount.getOrDefault(m.getKey(), BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)));
        }
        byMethod.sort(Comparator.comparing(MethodRow::amount, Comparator.reverseOrder())
                .thenComparing(MethodRow::method));

        List<OrgRow> byOrg = new ArrayList<>();
        for (Map.Entry<Long, int[]> m : orgCount.entrySet()) {
            Long orgId = m.getKey();
            String name = orgId == null ? "公共池（未指定院区）"
                    : orgNames.getOrDefault(orgId, "院区 #" + orgId);
            byOrg.add(new OrgRow(orgId, name, m.getValue()[0],
                    orgAmount.getOrDefault(orgId, BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)));
        }
        byOrg.sort(Comparator.comparing((OrgRow r) -> r.orgId() == null)
                .thenComparing(OrgRow::amount, Comparator.reverseOrder())
                .thenComparing(OrgRow::orgName));

        // 按经手人（v7.8）：谁退的钱要查得到。没记操作人的那一桶（历史接口直调）排最后，不冒充某个真人
        List<OperatorRow> byOperator = new ArrayList<>();
        for (Map.Entry<String, int[]> m : operatorCount.entrySet()) {
            byOperator.add(new OperatorRow(m.getKey().isEmpty() ? null : m.getKey(), m.getValue()[0],
                    operatorAmount.getOrDefault(m.getKey(), BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)));
        }
        byOperator.sort(Comparator.comparing((OperatorRow r) -> r.operator() == null)
                .thenComparing(OperatorRow::amount, Comparator.reverseOrder())
                .thenComparing(r -> r.operator() == null ? "" : r.operator()));

        return new RefundLedger(period, from, to, operatorFilter, rows, truncated, 1, REFUND_LIMIT, false, count,
                amount.setScale(2, RoundingMode.HALF_UP), orphanCount,
                orphanAmount.setScale(2, RoundingMode.HALF_UP), byOrg, byOperator, byMethod, list,
                "只列退款单（status=RECORDED、reversal_of 为空、金额为负），金额一律按正数展示——账上它是负数、"
                        + "减的是「已收」。每行的「账单净收」= 这张单全部有效收款相加（含退款，所以退完多收会归零），"
                        + "「累计已退」= 这张单所有退款单合计，「剩余多收」= 净收 − 应收（小于 0 记 0）——"
                        + "退干净的单这一栏是 0，账单也该回到 ISSUED 或 SETTLED。孤儿账单（档案已删）上的退款单列，不进任何合计",
                "这张表只读；退款在「长者档案」的账单里操作。账期按账单账期过滤，日期区间按退款发生时间过滤——"
                        + "跨月退款（11 月的单 12 月退）只出现在 11 月账期里，按日期筛也能找到它");
    }

    /**
     * 每张单的「净收」与「累计已退」：一条 group by 拿齐（净收口径与 {@link #receivedOf} 一字不差）。
     * 返回 {@code [netPaid, refunded]}，两者都为正数口径（refunded 是负数的相反数）。
     */
    private Map<Long, BigDecimal[]> netAndRefundByBill(long tid, Set<Long> ids) {
        Map<Long, BigDecimal[]> m = new HashMap<>();
        if (ids == null || ids.isEmpty()) {
            return m;
        }
        String ph = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[ids.size() + 1];
        args[0] = tid;
        int i = 1;
        for (Long id : ids) {
            args[i++] = id;
        }
        for (Map<String, Object> r : jdbc.queryForList(
                "select bill_id, sum(amount) as net_paid, "
                        + "sum(case when amount < 0 then -amount else 0 end) as refunded "
                        + "from payments where tenant_id = ? and status = 'RECORDED' and reversal_of is null "
                        + "and bill_id in (" + ph + ") group by bill_id", args)) {
            Object bid = r.get("bill_id");
            if (bid instanceof Number n) {
                m.put(n.longValue(), new BigDecimal[]{
                        toMoney(r.get("net_paid")), toMoney(r.get("refunded"))});
            }
        }
        return m;
    }

    private static BigDecimal toMoney(Object v) {
        if (v == null) {
            return BigDecimal.ZERO;
        }
        return v instanceof BigDecimal bd ? bd : new BigDecimal(v.toString());
    }

    /** {@code yyyy-MM-dd} 日期参数（空 = 不限）；格式错了直接 400，不猜「是不是想传月份」 */
    private static LocalDate parseDay(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.PARAM_INVALID, label + "要写成 yyyy-MM-dd（收到：" + raw + "）");
        }
    }

    /**
     * 退款台账导出 CSV（v7.4）：与 {@link #refundLedger} 同一份计算（直接复用全量 {@code buildRefundLedger}），
     * 段 = 表头（账期/日期区间/笔数金额/孤儿）／按院区／按经手人／按方式／明细／口径注。
     * <b>导出不分页（v7.9）</b>：一次把 {@code REFUND_LIMIT} 内的行都摊开——纸上没有「翻页」这件事。
     */
    public FeeService.CsvSheet refundLedgerCsv(String rawPeriod, Long orgFilter, String fromRaw, String toRaw,
                                              String rawOperator) {
        RefundLedger r = buildRefundLedger(rawPeriod, orgFilter, fromRaw, toRaw, rawOperator);
        StringBuilder sb = new StringBuilder();
        sb.append("账期,").append(r.period() == null ? "全部" : r.period()).append('\n');
        sb.append("退款发生时间,").append(r.from() == null ? "不限" : r.from().toString())
                .append(" ~ ").append(r.to() == null ? "不限" : r.to().toString()).append('\n');
        if (r.operator() != null) {
            sb.append("筛选：经手人,").append(NONE_OPERATOR.equals(r.operator()) ? "未记录（接口直调）" : r.operator())
                    .append('\n');
        }
        sb.append("退款合计,").append(r.refundCount()).append(" 笔 / ")
                .append(r.refundAmount().toPlainString()).append(" 元\n");
        sb.append("孤儿退款,").append(r.orphanCount()).append(" 笔 / ")
                .append(r.orphanAmount().toPlainString()).append(" 元（不进任何合计）\n");
        sb.append("按院区（只算可判归属的退款）：\n");
        for (OrgRow o : r.byOrg()) {
            sb.append(csvCell(o.orgName())).append(',').append(o.count()).append(" 笔 / ")
                    .append(o.amount().toPlainString()).append(" 元\n");
        }
        sb.append("按经手人（没记操作人的单列最后一桶）：\n");
        for (OperatorRow o : r.byOperator()) {
            sb.append(csvCell(o.operator() == null ? "未记录（接口直调）" : o.operator())).append(',')
                    .append(o.count()).append(" 笔 / ")
                    .append(o.amount().toPlainString()).append(" 元\n");
        }
        sb.append("按退款方式：\n");
        for (MethodRow m : r.byMethod()) {
            sb.append(csvCell(m.method())).append(',').append(m.count()).append(" 笔 / ")
                    .append(m.amount().toPlainString()).append(" 元\n");
        }
        sb.append('\n');
        sb.append("退款单ID,账单号,账期,老人,档案号,院区,退款金额,方式,回单号,退款时间,操作人,原单应收,账单净收,")
                .append("累计已退,剩余多收,账单状态,备注\n");
        int rows = 0;
        for (RefundRow x : r.list()) {
            sb.append(x.id()).append(',').append(csvCell(x.billNo())).append(',').append(csvCell(x.period()))
                    .append(',').append(csvCell(x.elderName())).append(',').append(csvCell(x.elderNo())).append(',')
                    .append(csvCell(x.orgName())).append(',').append(x.amount().toPlainString()).append(',')
                    .append(csvCell(x.method())).append(',').append(csvCell(x.voucherNo())).append(',')
                    .append(x.refundedAt() == null ? "" : FLOW_TS.format(x.refundedAt())).append(',')
                    .append(csvCell(x.operatorName())).append(',').append(x.billDue().toPlainString()).append(',')
                    .append(x.billReceived().toPlainString()).append(',').append(x.billRefunded().toPlainString())
                    .append(',').append(x.billOverpaid().toPlainString()).append(',')
                    .append(csvCell(x.billStatus())).append(',').append(csvCell(x.note())).append('\n');
            rows++;
        }
        sb.append('\n');
        sb.append("注,").append(csvCell(r.statusNote())).append('\n');
        sb.append("提示,").append(csvCell(r.hint())).append('\n');
        String ym = r.period() == null ? "all" : r.period().replace("-", "");
        String org = orgFilter == null ? "" : "-org" + orgFilter;
        return new FeeService.CsvSheet(sb.toString(), rows, "bill-refunds-" + ym + org + ".csv");
    }

    /** 一次批量退款的张数上限（防误点：清单几百张时先缩院区，别一口气退光） */
    private static final int BATCH_LIMIT = 200;

    /**
     * 批量退款（v7.6）：把当前账期的多收待退清单一次退完，或者按给定的账单 id 逐张退。
     *
     * <p><b>不做整体回滚。</b>这不是「一张单的多笔操作」，是「多张单各退一次」——每张单的退款都独立成立
     * （有自己的负数单、自己的审计行、自己的账单状态推进），退回一张不影响另一张。硬套一个大事务只有两个后果：
     * 一张单状态不对就整批白退，和「更正记录」的意图正好相反。所以逐张调用 {@link #refund}，
     * 单张失败就把原因记进 {@code items}，其余照做。</p>
     *
     * <p><b>目标是「清单」不是「全部多收单」</b>：不传 {@code ids} 时取 {@link FeeService#aging}（{@code asOf} 缺省今天）
     * 的 {@code overpaidBills}——只含有档案的单（没有档案的连退给谁都判不了，逐张退也给不出地址）。
     * 这张清单扫的是全部 {@code ISSUED} 单里的多收（<b>本身就跨账期</b>），按 {@code DataScope} 过滤过，
     * 批量自然只动自己有权的院区。</p>
     *
     * <p><b>为什么 {@code method} 必须给</b>：一次退几十笔，钱到底是现金还是原路退回，事后只能靠这一栏。
     * 逐张填一次「方式」比让系统默认猜一次安全得多（v7.3 的单张退款也把 {@code method} 定为必填）。</p>
     *
     * @param cmd {@code ids} 空 = 走清单全退；{@code period} 空 = 清单里全部账期，给了则只退那个账期的行（本地过滤，
     *            不是「必须等于当前账期」的校验）
     */
    public BatchRefundResult batchRefund(BatchRefundCmd cmd) {
        if (cmd == null) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "请求体不能为空：method 必填（CASH/BANK/WECHAT/ALIPAY/OTHER，钱怎么出去的）");
        }
        String method = normalizeMethod(cmd.method());
        long tid = TenantContext.requireTenantId();

        List<FeeBill> targets = new ArrayList<>();
        // 清单路径的姓名／院区 aging 已经查齐，直接带过来（ids 路径不额外查：调用方本来就知道这批是谁）
        Map<Long, String> elderNameOf = new HashMap<>();
        Map<Long, String> orgNameOf = new HashMap<>();
        String period;
        if (cmd.ids() != null && !cmd.ids().isEmpty()) {
            if (cmd.ids().size() > BATCH_LIMIT) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "一次最多退 " + BATCH_LIMIT + " 张（收到 " + cmd.ids().size()
                                + " 张）：再多请按院区分批，或直接用清单全退");
            }
            period = null;
            for (Long id : cmd.ids()) {
                targets.add(id == null ? null : feeBillMapper.selectById(id));
            }
        } else {
            // aging 的 overpaidBills 扫的是「全部 ISSUED 单里已收 > 应收的」，本身跨账期；
            // 所以 period 不是「必须等于当前账期」，而是「只退这个账期的那些行」的过滤器
            FeeService.AgingResult ag = feeService.aging(null, 20);
            List<FeeService.AgingOverpaidBill> over = ag.overpaidBills();
            period = null;
            if (cmd.period() != null && !cmd.period().isBlank()) {
                final String want = feeService.normalizePeriod(cmd.period());
                period = want;
                over = over.stream().filter(o -> want.equals(o.period())).collect(Collectors.toList());
            }
            if (over.size() > BATCH_LIMIT) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "多收清单有 " + over.size() + " 张，超过一次上限 " + BATCH_LIMIT
                                + "：先按院区缩窄，或逐张退");
            }
            for (FeeService.AgingOverpaidBill o : over) {
                FeeBill b = o.billNo() == null ? null : billByNo(o.billNo());
                targets.add(b);
                if (b != null) {
                    elderNameOf.put(b.getId(), o.elderName());
                    orgNameOf.put(b.getId(), o.orgName());
                }
            }
        }

        String note = (cmd.note() == null || cmd.note().isBlank()) ? "批量退款" : cmd.note();
        int total = 0;
        int ok = 0;
        int failed = 0;
        BigDecimal sum = BigDecimal.ZERO;
        List<BatchRefundItem> items = new ArrayList<>();
        for (FeeBill b : targets) {
            total++;
            if (b == null) {
                failed++;
                items.add(new BatchRefundItem(-1L, null, null, null, null, false,
                        BigDecimal.ZERO, BigDecimal.ZERO, "账单不存在（可能刚被作废或 id 传错）"));
                continue;
            }
            String elderName = elderNameOf.get(b.getId());
            String orgName = orgNameOf.get(b.getId());
            if (b.getElderId() == null) {
                failed++;
                items.add(new BatchRefundItem(b.getId(), b.getBillNo(), null, elderName, orgName, false,
                        BigDecimal.ZERO, BigDecimal.ZERO, "这张账单没有老人档案，判不出退给谁（不猜）"));
                continue;
            }
            try {
                RefundResult r = refund(b.getElderId(), b.getId(),
                        new RefundCmd(null, method, cmd.voucherNo(), note));
                ok++;
                BigDecimal amt = money(r.payment() == null ? null : r.payment().getAmount()).abs();
                sum = sum.add(amt);
                items.add(new BatchRefundItem(b.getId(), b.getBillNo(), b.getElderId(), elderName, orgName, true,
                        amt, money(r.overpaidRemaining()), null));
                // v7.16：这张单自己的 payment.refund 由这里补写。批量是 this.refund(...)，
                // 单张端点上那行 @Audit 走的是切面代理，内部调用根本不经过代理，一行都不会记。
                // 写失败只降级落盘（AuditTrail 不抛出）：钱已经退出去了，不能因为留痕失败让这张变成 failed。
                auditTrail.write("payment.refund", "data", "payment", String.valueOf(b.getId()),
                        refundDigest(b, amt, method, cmd.voucherNo(), r));
            } catch (BizException e) {
                failed++;
                items.add(new BatchRefundItem(b.getId(), b.getBillNo(), b.getElderId(), elderName, orgName, false,
                        BigDecimal.ZERO, BigDecimal.ZERO, e.getMessage()));
            }
        }

        return new BatchRefundResult(period, total, ok, failed, sum.setScale(2, RoundingMode.HALF_UP), items,
                "逐张退、不整体回滚：一张单状态不对（已退干净／被作废／超过多收）只记这一条的 error，其余照退。"
                        + "不传 ids 时退的是 GET /bills/aging 的 overpaidBills——只含有档案的多收单、跨全部账期；"
                        + "传 period 只退那个账期。金额一律正数（账上退款单是负数，减的是已收）。"
                        + "failed > 0 时先看 error：「没有多收」通常是被别人先退过了，不要重复处理；"
                        + "total = 0 说明这批已经退干净了，不是错",
                "台账在 GET /bills/refunds；单张退款在长者档案的账单里。批量退款每一张都单独立审计行"
                        + "（payment.refund），批量这个动作本身另记 payment.refund.batch");
    }

    /**
     * 批量退款里「这一张」的审计摘要（v7.16）：落 {@code after_digest}，键名与单张退款那条对得上话
     * （{@code billNo} 能直接搜到单、{@code refunded} 是这次退出去的钱）。
     */
    private Map<String, Object> refundDigest(FeeBill b, BigDecimal amt, String method, String voucherNo,
                                             RefundResult r) {
        Map<String, Object> d = new java.util.LinkedHashMap<>();
        d.put("batch", true);
        d.put("billId", b.getId());
        d.put("billNo", b.getBillNo());
        d.put("elderId", b.getElderId());
        d.put("refunded", amt);
        d.put("method", method);
        d.put("voucherNo", voucherNo == null ? null : cut(voucherNo, 64));
        d.put("paymentId", r == null || r.payment() == null ? null : r.payment().getId());
        d.put("overpaidRemaining", r == null ? null : money(r.overpaidRemaining()));
        return d;
    }

    /** 按单号取账单（{@code bill_no} 是租户内裸键唯一，最多一张；查不到给 null 让调用方记失败） */
    private FeeBill billByNo(String billNo) {
        List<FeeBill> l = feeBillMapper.selectList(new LambdaQueryWrapper<FeeBill>()
                .eq(FeeBill::getBillNo, billNo));
        return l.isEmpty() ? null : l.get(0);
    }

    /** CSV 单元格（与 {@code ElderService}/{@code FeeService} 同一套转义） */
    private static String csvCell(Object v) {
        if (v == null) {
            return "";
        }
        String t = String.valueOf(v);
        if (t.indexOf(',') >= 0 || t.indexOf('"') >= 0 || t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
            return "\"" + t.replace("\"", "\"\"") + "\"";
        }
        return t;
    }

    /**
     * 收一笔钱：插一条正数收款，钱刚够了就把账单推到 SETTLED。
     *
     * <p><b>先认重复、再判状态</b>：同一个回单号、同一笔金额，就是同一个请求重复到达（手抖点两次、
     * 网络重发），不管账单现在是什么状态，都回同一笔 + {@code repeat=true}。状态判据管的是「新的钱」，
     * 不是「同一笔钱再看一遍」——要是先判状态，收满的那一笔重复点击就会收到「已结清」，
     * 明明是同一件事却被当成两件事（2026-12-28 实测踩过）。</p>
     */
    @Transactional
    public CreateResult create(long elderId, long billId, CreateCmd cmd) {
        FeeBill bill = feeService.getOfElder(elderId, billId);
        long tid = TenantContext.requireTenantId();

        if (cmd == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "请求体不能为空：amount 与 method 必填");
        }
        BigDecimal amt = money(cmd.amount());
        if (amt.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "收款金额必须大于 0（冲回请走冲回接口）：" + amt);
        }
        String method = normalizeMethod(cmd.method());
        String voucherNo = trimToNull(cmd.voucherNo(), 64, "回单号");
        String voucherKey = voucherNo == null
                ? "CASH-" + bill.getId() + "-" + System.nanoTime()
                : "V:" + voucherNo;

        if (voucherNo != null) {
            Payment same = findByVoucherKey(bill.getId(), voucherKey);
            if (same != null) {
                return replay(same, amt, voucherNo, tid);
            }
        }

        lockBill(tid, bill.getId());
        bill = feeBillMapper.selectById(bill.getId());

        String st = bill.getStatus();
        if ("CANCELLED".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "已作废的账单不能收款：" + bill.getBillNo() + "（要收就重新出账成下一版）");
        }
        if ("DRAFT".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "还没出账（DRAFT）就收款：" + bill.getBillNo() + "（先出账，钱才有对应的应收）");
        }
        if ("SETTLED".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "已结清的账单不用再收：" + bill.getBillNo());
        }
        if (!"ISSUED".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "只有已出账（ISSUED）的账单能收款：当前状态 " + st);
        }

        BigDecimal due = money(bill.getAmount());
        BigDecimal received = receivedOf(tid, bill.getId());
        BigDecimal after = received.add(amt);
        if (after.compareTo(due) > 0) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "收款超额：应收 " + due + "，已收 " + received + "，本次 " + amt
                            + "（最多还能收 " + due.subtract(received) + "）");
        }

        Payment p = new Payment();
        p.setTenantId(tid);
        p.setBillId(bill.getId());
        p.setAmount(amt);
        p.setMethod(method);
        p.setVoucherNo(voucherNo);
        p.setVoucherKey(voucherKey);
        p.setPaidAt(LocalDateTime.now());
        p.setOperatorId(TenantContext.currentUserIdOrZero());
        TenantContext.Principal principal = TenantContext.get();
        p.setOperatorName(principal == null ? null : shorten(principal.operatorName(), 64));
        p.setStatus("RECORDED");
        p.setReversalOf(null);
        p.setNote(trimToNull(cmd.note(), 512, "备注"));

        try {
            paymentMapper.insert(p);
        } catch (DuplicateKeyException dup) {
            // 并发兜底：两个请求同时穿过上面的查重，靠唯一键只放行一条；后到的那条在这里认出「同一笔」
            Payment same = findByVoucherKey(bill.getId(), voucherKey);
            if (same == null) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "回单号 " + voucherNo + " 重复写入但查不到原记录（并发下请重试一次）：本次 " + amt + " 元");
            }
            return replay(same, amt, voucherNo, tid);
        }

        BigDecimal nowReceived = received.add(amt);
        if (nowReceived.compareTo(due) == 0) {
            bill.setStatus("SETTLED");
            feeBillMapper.updateById(bill);
            bill = feeBillMapper.selectById(bill.getId());
        }
        Payment fresh = paymentMapper.selectById(p.getId());
        return new CreateResult(fresh, bill, nowReceived, due.subtract(nowReceived), false);
    }

    /**
     * 冲回一笔收款：记一条负数单（指向原收款），原收款置 REVERSED。
     *
     * <p>顺序上是「先冲钱、再冲账」（§4.92）：账单若已被冲到钱以下，状态退回 {@code ISSUED}，
     * 之后才允许冲正账单本身。所以 {@code FeeService#reverse} 里有「有收款先冲回」的门。</p>
     *
     * <p>负数单不进「有效收款」的合计（判据带 {@code reversal_of is null}），它只是账面对冲凭证。</p>
     */
    @Transactional
    public ReverseResult reverse(long elderId, long billId, long paymentId, String reason) {
        FeeBill bill = feeService.getOfElder(elderId, billId);
        Payment p = paymentMapper.selectById(paymentId);
        requireReversible(p, bill.getId(), paymentId);

        long tid = TenantContext.requireTenantId();
        lockBill(tid, bill.getId());
        bill = feeBillMapper.selectById(bill.getId());
        // v7.17：锁账单行之后必须重取这笔收款「此刻」的样子再校验一次。锁前那次只是「快速失败」——
        // 两个请求同时冲同一笔收款时都会通过它，然后各插一条负数单，一笔钱被冲两次。
        // 重取只能用锁定读（for update），不能再用 selectById：普通 SELECT 在 REPEATABLE READ 下走事务开始时的
        // 快照（看不到前一个事务刚提交的 REVERSED），而且同一条语句第二次调用会被 MyBatis 一级缓存直接返回
        // 第一份对象——v7.17 第一版就是这么红的（三路并发全部看到 RECORDED、插了 3 条负数单）。
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select bill_id, status, reversal_of from payments where tenant_id = ? and id = ? for update",
                tid, paymentId);
        requireReversibleRow(rows.isEmpty() ? null : rows.get(0), bill.getId(), paymentId);

        String why = (reason == null || reason.isBlank()) ? "未填原因" : reason.trim();
        String orig = p.getVoucherNo() == null ? ("#" + p.getId()) : (p.getVoucherNo() + " / #" + p.getId());

        Payment neg = new Payment();
        neg.setTenantId(tid);
        neg.setBillId(bill.getId());
        neg.setAmount(money(p.getAmount()).negate());
        neg.setMethod(p.getMethod());
        neg.setVoucherNo(null);
        neg.setVoucherKey("REV-" + p.getId() + "-" + System.nanoTime());
        neg.setPaidAt(LocalDateTime.now());
        neg.setOperatorId(TenantContext.currentUserIdOrZero());
        TenantContext.Principal principal = TenantContext.get();
        neg.setOperatorName(principal == null ? null : shorten(principal.operatorName(), 64));
        neg.setStatus("RECORDED");
        neg.setReversalOf(p.getId());
        neg.setNote(cut("冲回收款 " + orig + "（原因：" + why + "）", 512));
        paymentMapper.insert(neg);

        p.setStatus("REVERSED");
        p.setReversedAt(LocalDateTime.now());
        paymentMapper.updateById(p);

        BigDecimal received = receivedOf(tid, bill.getId());
        BigDecimal due = money(bill.getAmount());
        if ("SETTLED".equals(bill.getStatus()) && received.compareTo(due) < 0) {
            bill.setStatus("ISSUED");
            feeBillMapper.updateById(bill);
            bill = feeBillMapper.selectById(bill.getId());
        }

        Payment freshNeg = paymentMapper.selectById(neg.getId());
        Payment freshOrig = paymentMapper.selectById(p.getId());
        return new ReverseResult(freshNeg, freshOrig, bill, received, due.subtract(received));
    }

    /**
     * 退一笔多收（v7.3）：给「已收 > 应收」的账单记一条负数收款，钱退给家属。
     *
     * <p><b>为什么是负数收款、不是冲回</b>：冲回的意思是「这笔收错了」——原单要置 REVERSED、负数单要指向它，账面净额才不变。
     * 多收不是收错，是「应收少了 / 收多了」，原来那笔钱确实进过账；所以原收款单原样保留，另记一条 {@code amount < 0}、
     * {@code reversal_of} 为空、{@code status=RECORDED} 的单。它按既有的「有效收款」判据（RECORDED 且 reversal_of 为空）
     * 自动进「已收」的净额，退完多收归零，账龄里的 {@code overpaid} 与清单自己消失——不另做「已退」列，也不改任何表。</p>
     *
     * <p>三条边界：① 只能退「多收」那部分，{@code amount} 缺省 = 全部多收，超过多收 400（退成欠款请走冲回重收）；
     * ② 没有多收的单直接 400，别让人用退款去做「预收退回」；③ 回单号走独立键空间 {@code REF:}，与收款同号不串。</p>
     */
    @Transactional
    public RefundResult refund(long elderId, long billId, RefundCmd cmd) {
        FeeBill bill = feeService.getOfElder(elderId, billId);
        long tid = TenantContext.requireTenantId();

        if (cmd == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "请求体不能为空：method 必填（refundAmount 缺省 = 退全部多收）");
        }
        String method = normalizeMethod(cmd.method());
        String voucherNo = trimToNull(cmd.voucherNo(), 64, "回单号");
        String voucherKey = voucherNo == null
                ? "CASHREF-" + bill.getId() + "-" + System.nanoTime()
                : "REF:" + voucherNo;

        if (voucherNo != null) {
            Payment same = findByVoucherKey(bill.getId(), voucherKey);
            if (same != null) {
                return refundReplay(same, cmd.refundAmount() == null ? null : money(cmd.refundAmount()), voucherNo, tid);
            }
        }

        lockBill(tid, bill.getId());
        bill = feeBillMapper.selectById(bill.getId());

        String st = bill.getStatus();
        if ("CANCELLED".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "已作废的账单没有钱可退：" + bill.getBillNo() + "（作废是账面抵扣，钱要走冲回）");
        }
        if ("DRAFT".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "还没出账（DRAFT）的账单上没有钱可退：" + bill.getBillNo());
        }
        if (!"ISSUED".equals(st) && !"SETTLED".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "只有已出账或已结清的账单能退款：当前状态 " + st);
        }

        BigDecimal due = money(bill.getAmount());
        BigDecimal received = receivedOf(tid, bill.getId());
        BigDecimal over = received.subtract(due);
        if (over.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "这张单没有多收，不用退：应收 " + due + "，已收 " + received
                            + "（钱收错了走冲回，钱不够继续收）");
        }
        BigDecimal amt = cmd.refundAmount() == null ? over : money(cmd.refundAmount());
        if (amt.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "退款金额必须大于 0：" + amt);
        }
        if (amt.compareTo(over) > 0) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "退款超额：应收 " + due + "，已收 " + received + "，多收 " + over + "，本次 " + amt
                            + "（最多能退 " + over + "；退成欠款请走冲回）");
        }

        Payment neg = new Payment();
        neg.setTenantId(tid);
        neg.setBillId(bill.getId());
        neg.setAmount(amt.negate());
        neg.setMethod(method);
        neg.setVoucherNo(voucherNo);
        neg.setVoucherKey(voucherKey);
        neg.setPaidAt(LocalDateTime.now());
        neg.setOperatorId(TenantContext.currentUserIdOrZero());
        TenantContext.Principal principal = TenantContext.get();
        neg.setOperatorName(principal == null ? null : shorten(principal.operatorName(), 64));
        neg.setStatus("RECORDED");
        neg.setReversalOf(null);
        neg.setNote(cut("多收退款：" + amt + " 元（应收 " + due + "，已收 " + received + "，" + trimToNull(cmd.note(), 200, "备注") + "）", 512));

        try {
            paymentMapper.insert(neg);
        } catch (DuplicateKeyException dup) {
            Payment same = findByVoucherKey(bill.getId(), voucherKey);
            if (same == null) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "回单号 " + voucherNo + " 重复写入但查不到原记录（并发下请重试一次）：本次退款 " + amt + " 元");
            }
            return refundReplay(same, amt, voucherNo, tid);
        }

        BigDecimal nowReceived = received.subtract(amt);
        // 账单状态只能由钱推着走，两个方向都要推（2026-12-29 手测抓到的口径漏洞）：
        // ① 已结清的单被退到应收之下 → 退回 ISSUED；② 原来多收挂着（历史遗留的 ISSUED 单）退成「刚刚好」→ 该结清就结清
        if ("SETTLED".equals(bill.getStatus()) && nowReceived.compareTo(due) < 0) {
            bill.setStatus("ISSUED");
            feeBillMapper.updateById(bill);
            bill = feeBillMapper.selectById(bill.getId());
        } else if (!"SETTLED".equals(bill.getStatus()) && nowReceived.compareTo(due) == 0) {
            bill.setStatus("SETTLED");
            feeBillMapper.updateById(bill);
            bill = feeBillMapper.selectById(bill.getId());
        }
        Payment fresh = paymentMapper.selectById(neg.getId());
        return new RefundResult(fresh, bill, nowReceived, due.subtract(nowReceived), over.subtract(amt), false);
    }

    /** 同一退款回单号又来了：金额一致（或不填金额）→ 原样回（{@code repeat=true}、不新增记账）；不一致 → 400 */
    private RefundResult refundReplay(Payment exist, BigDecimal amt, String voucherNo, long tid) {
        BigDecimal wasAmt = money(exist.getAmount()).abs();
        if (exist.getReversalOf() == null && (amt == null || amt.compareTo(wasAmt) == 0)) {
            long billId = exist.getBillId();
            FeeBill fresh = feeBillMapper.selectById(billId);
            BigDecimal due = money(fresh.getAmount());
            BigDecimal received = receivedOf(tid, billId);
            BigDecimal over = received.subtract(due).max(BigDecimal.ZERO);
            return new RefundResult(exist, fresh, received, due.subtract(received), over, true);
        }
        throw new BizException(ErrorCode.PARAM_INVALID,
                "回单号 " + voucherNo + " 在这张账单上已经退过一笔（" + wasAmt + " 元，id=" + exist.getId()
                        + "），与本次 " + amt + " 元不一致；同一笔退款不要录两次，金额确实不同就换一个回单号");
    }

    /** 按去重键找回同一账单上已录的那笔收款（有回单号才有键，现金不查） */
    private Payment findByVoucherKey(long billId, String voucherKey) {
        return paymentMapper.selectOne(new LambdaQueryWrapper<Payment>()
                .eq(Payment::getBillId, billId)
                .eq(Payment::getVoucherKey, voucherKey)
                .last("limit 1"));
    }

    /**
     * 同一回单号又来了：金额一致 → 原样回（{@code repeat=true}，账单状态取当前真实值）；
     * 金额不一致 → 400。回放不看账单状态，理由见 {@link #create} 的说明。
     */
    private CreateResult replay(Payment exist, BigDecimal amt, String voucherNo, long tid) {
        if (exist.getReversalOf() == null && money(exist.getAmount()).compareTo(amt) == 0) {
            long billId = exist.getBillId();
            FeeBill fresh = feeBillMapper.selectById(billId);
            BigDecimal due = money(fresh.getAmount());
            BigDecimal received = receivedOf(tid, billId);
            return new CreateResult(exist, fresh, received, due.subtract(received), true);
        }
        throw new BizException(ErrorCode.PARAM_INVALID,
                "回单号 " + voucherNo + " 在这张账单上已经录过一笔（" + exist.getAmount()
                        + " 元，id=" + exist.getId() + "）"
                        + (exist.getReversalOf() != null ? "，那还是一张冲回单" : "")
                        + "，与本次 " + amt + " 元不一致；同一笔收款不要录两次，金额确实不同就换一个回单号");
    }

    /**
     * 有效收款合计：{@code status=RECORDED 且 reversal_of IS NULL}。
     * 冲回单（负数、有 reversal_of）不参与——它只用于和原收款在账面上相加为 0。
     */
    private BigDecimal receivedOf(long tid, long billId) {
        BigDecimal v = jdbc.queryForObject(
                "select coalesce(sum(amount), 0) from payments "
                        + "where tenant_id = ? and bill_id = ? and status = 'RECORDED' and reversal_of is null",
                BigDecimal.class, tid, billId);
        return money(v);
    }

    /**
     * 冲回的前置校验（锁前用实体、锁后用锁定读回来的那一行，判据只有这一份）：
     * 收款存在且属于这张单、不是冲回单本身、还没被冲回过。
     */
    private void requireReversible(Payment p, long billId, long paymentId) {
        if (p == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "这笔收款不存在：" + paymentId);
        }
        requireReversibleRow(Map.of(
                "bill_id", p.getBillId() == null ? 0L : p.getBillId(),
                "reversal_of", p.getReversalOf() == null ? 0L : p.getReversalOf(),
                "status", p.getStatus() == null ? "" : p.getStatus()), billId, paymentId);
    }

    /** 同一份判据作用在「库里此刻那一行」（锁定读的 Map）：bill_id / reversal_of / status */
    private void requireReversibleRow(Map<String, Object> row, long billId, long paymentId) {
        if (row == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "这笔收款不存在：" + paymentId);
        }
        Object rid = row.get("bill_id");
        if (!(rid instanceof Number n) || n.longValue() != billId) {
            throw new BizException(ErrorCode.NOT_FOUND, "这笔收款不存在：" + paymentId);
        }
        Object rev = row.get("reversal_of");
        if (rev != null && (!(rev instanceof Number rn) || rn.longValue() != 0L)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "冲回单本身不能再冲回：" + paymentId);
        }
        if ("REVERSED".equals(row.get("status"))) {
            throw new BizException(ErrorCode.PARAM_INVALID, "这笔收款已经冲回过：" + paymentId);
        }
    }

    /** 锁账单行：同账单的收款/冲回串行，避免两笔并发各自看不到对方而超收 */
    private void lockBill(long tid, long billId) {
        jdbc.queryForObject("select id from fee_bills where tenant_id = ? and id = ? for update",
                Long.class, tid, billId);
    }

    private BigDecimal money(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
    }

    private String normalizeMethod(String raw) {
        String m = raw == null ? "" : raw.trim().toUpperCase();
        if (!METHODS.contains(m)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "收款方式只认 " + String.join("/", METHODS) + "，收到：" + (raw == null ? "空" : raw));
        }
        return m;
    }

    private String trimToNull(String raw, int max, String label) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        if (t.length() > max) {
            throw new BizException(ErrorCode.PARAM_INVALID, label + "太长（最多 " + max + " 字符）：" + t.length() + " 字符");
        }
        return t;
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String shorten(String s, int max) {
        return s == null ? null : cut(s, max);
    }

    /** 收款请求：金额必填；方式必填；回单号可空（现金没有）；备注可空 */
    /** 流水一行：一张收款单（含冲回单），带账单号与老人，界面直接展示、不替人合并 */
    public record FlowRow(long id, long billId, String billNo, String period, Long elderId, String elderName,
                          String elderNo, Long orgId, String orgName, BigDecimal amount, String method,
                          String voucherNo, LocalDateTime paidAt, String operatorName, String kind,
                          Long reversalOf, LocalDateTime reversedAt, String note) {
    }

    /** 按院区的合计（只算有效收款；{@code orgId} 为空 = 租户公共池；孤儿账单上的钱不进来） */
    public record OrgRow(Long orgId, String orgName, int count, BigDecimal amount) {
    }

    /** 按收款方式的合计（只算有效收款；冲回单不进来，否则现金/转账的账面对不上） */
    public record MethodRow(String method, int count, BigDecimal amount) {
    }

    /**
     * 按经手人的退款合计（v7.8，只算退款，孤儿不进）。{@code operator=null} 表示这一笔没记操作人
     * （历史接口直调或系统补录），单列一桶、不冒充某个真人。
     */
    public record OperatorRow(String operator, int count, BigDecimal amount) {
    }

    /**
     * 收款流水（v5.83）：账期 + 各种合计 + 按方式 + 明细。
     *
     * <p>{@code rows} 是范围内的总条数（含冲回单与已冲回原单），{@code list} 最多 {@code FLOW_LIMIT} 行，
     * 超了 {@code truncated=true}——合计按全量算，不按截断后的算，否则「显示的明细加不出合计」又成一笔糊涂账。</p>
     *
     * <p>{@code byOrg}（v5.84）只算有效收款，与 {@code recordedAmount} 同源：各桶相加必须等于它，
     * 公共池（{@code orgId} 为空）单独一桶排最后，孤儿账单上的钱不进这个分组（它们已在 {@code orphanCount}）。</p>
     *
     * <p>{@code page}/{@code pageSize}/{@code hasMore}（v7.10）：点名的只有明细——合计与分桶永远按全量，
     * {@code hasMore} 说「后面还有没有」，翻过末尾回空表而不是报错。</p>
     *
     * <p>{@code operator}（v7.12）回显经手人筛选（空 = 不筛，{@code __none__} = 只看没记操作人的单）；
     * {@code byOperator} 只算有效收款、各桶相加等于 {@code recordedAmount}，{@code operator=null} 的一桶排最后。</p>
     */
    public record Flow(String period, LocalDate periodStart, LocalDate periodEnd, String operator, int rows,
                       boolean truncated, int page, int pageSize, boolean hasMore,
                       int recordedCount, BigDecimal recordedAmount,
                       int reversedCount, BigDecimal reversedAmount,
                       int reversalCount, BigDecimal reversalAmount,
                       int refundCount, BigDecimal refundAmount, BigDecimal receivedAmount,
                       int orphanCount, BigDecimal orphanAmount, List<OrgRow> byOrg,
                       List<OperatorRow> byOperator, List<MethodRow> byMethod, List<FlowRow> list,
                       String statusNote, String hint) {
    }

    /** 批量退款请求（v7.6）：{@code ids} 空 = 当前账期清单全退；{@code method} 必填 */
    public record BatchRefundCmd(List<Long> ids, String period, String method, String voucherNo, String note) {
    }

    /** 批量退款的一行：一张单成功与否 + 退了多少 + 还剩多少多收 + 失败原因 */
    public record BatchRefundItem(long billId, String billNo, Long elderId, String elderName, String orgName,
                                  boolean ok, BigDecimal refundedAmount, BigDecimal overpaidRemaining,
                                  String error) {
    }

    /**
     * 批量退款的结果（v7.6）：{@code succeeded + failed = total}，
     * {@code refundedAmount} 只累加成功的那些（合计按全量算，不按截断）；
     * {@code period} 是本次的账期过滤器（{@code null} = 全部账期）。
     */
    public record BatchRefundResult(String period, int total, int succeeded, int failed,
                                    BigDecimal refundedAmount, List<BatchRefundItem> items,
                                    String statusNote, String hint) {
    }

    /** 退款台账一行：一笔退款 + 它所在账单的当前账况（应收／净收／累计已退／剩余多收／状态） */
    public record RefundRow(long id, long billId, String billNo, String period, Long elderId, String elderName,
                            String elderNo, Long orgId, String orgName, BigDecimal amount, String method,
                            String voucherNo, LocalDateTime refundedAt, String operatorName, String note,
                            BigDecimal billDue, BigDecimal billReceived, BigDecimal billRefunded,
                            BigDecimal billOverpaid, String billStatus) {
    }

    /**
     * 退款台账（v7.4）：退款笔数与金额 + 按院区 + 按方式 + 明细。
     *
     * <p>{@code period}/{@code from}/{@code to}/{@code operator} 回显本次的条件（空 = 不限；
     * {@code operator} 为 {@code __none__} 表示只看没记操作人的单，v7.11），
     * {@code rows} 是范围内总条数、{@code list} 是第 {@code page} 页的 {@code pageSize} 行（v7.9），
     * 可分页区间的总上限是 {@code REFUND_LIMIT}，超了 {@code truncated=true}；{@code hasMore} 说「后面还有没有」。
     * 合计按全量算，不按截断后的算。</p>
     */
    public record RefundLedger(String period, LocalDate from, LocalDate to, String operator, int rows,
                               boolean truncated,
                               int page, int pageSize, boolean hasMore,
                               int refundCount, BigDecimal refundAmount,
                               int orphanCount, BigDecimal orphanAmount, List<OrgRow> byOrg,
                               List<OperatorRow> byOperator,
                               List<MethodRow> byMethod, List<RefundRow> list,
                               String statusNote, String hint) {
    }

    public record CreateCmd(BigDecimal amount, String method, String voucherNo, String note) {
    }

    /** 退款请求（v7.3）：{@code refundAmount} 可空 = 退全部多收；{@code method} 必填（钱怎么出去的要能对上）；回单号可空 */
    public record RefundCmd(BigDecimal refundAmount, String method, String voucherNo, String note) {
    }

    /** 收一笔的结果：这笔收款 + 账单当前状态 + 已收/未收（`repeat=true` 表示同回单号同金额，没有新记账） */
    public record CreateResult(Payment payment, FeeBill bill, BigDecimal received, BigDecimal outstanding,
                               boolean repeat) {
    }

    /** 冲回的结果：负数单 + 被冲回的原收款 + 账单当前状态 + 已收/未收 */
    public record ReverseResult(Payment reversal, Payment original, FeeBill bill,
                                BigDecimal received, BigDecimal outstanding) {
    }

    /** 退款的结果：负数退款单 + 账单当前状态 + 已收/未收 + 还剩多少多收（0 = 退干净了） */
    public record RefundResult(Payment payment, FeeBill bill, BigDecimal received, BigDecimal outstanding,
                               BigDecimal overpaidRemaining, boolean repeat) {
    }
}
