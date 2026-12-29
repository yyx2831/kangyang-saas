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
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
        fillRefundStats(bills);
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
        fillRefundStats(List.of(b));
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

        long tid = TenantContext.requireTenantId();
        FeeBill existing = findOne(elderId, ym.toString());
        if (existing != null) {
            fillItems(List.of(existing));
            return new GenResult(existing, true);
        }

        // v5.70：冲正之后可以重出。同账期的唯一键是 (tenant, elder, period, version)，
        // 所以「重出」不需要新列，只是 version 继续往上加；correction_of 恒为空（它只标记「我是某张单的负数冲正单」）。
        int version = nextVersion(tid, elderId, ym.toString());
        FeeBill bill = new FeeBill();
        bill.setTenantId(tid);
        bill.setElderId(elderId);
        bill.setPeriod(ym.toString());
        bill.setPeriodStart(ym.atDay(1));
        bill.setPeriodEnd(ym.atEndOfMonth());
        bill.setBillNo(billNo(ym, elderId, version));
        bill.setCareLevel(p.getCareLevel());
        bill.setStatus("DRAFT");
        bill.setVersion(version);
        bill.setCorrectionOf(null);
        bill.setGeneratedBy(TenantContext.currentUserIdOrZero());
        bill.setNote(version == 1
                ? "演示：按当前档案护理等级出账；账单是快照，改档案不回改已出账的账单"
                : "重出（第 " + version + " 版）：同账期前一版已被冲正，本版按当前档案重新计算");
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

    // ---------------- v5.79 出账（DRAFT → ISSUED，V14） ----------------

    /**
     * 出账：把一张 {@code DRAFT} 账单置为 {@code ISSUED}，并记下发出去的这一刻（{@code issued_at}）。
     *
     * <p>为什么单独一个动作而不是「生成即出账」：出账是「发给家属、开始要钱」的对外承诺，
     * 生成只是「把价算出来」。演示里两者常常连着点，但语义上是两件事；合成一步以后想「先批算、
     * 隔天再发」就做不到。方案 §4.92 的 vA 只做这一步。</p>
     *
     * <p>幂等靠状态：已经是 {@code ISSUED} 再点一次 → 200 + {@code repeat=true}，返回同一张、
     * 且**不改写** {@code issuedAt}（第二次点击不是一个新的出账事实）。{@code CANCELLED} → 400；
     * {@code SETTLED} → 400（钱都收了，不需要再出账）。</p>
     *
     * <p>本版不推进到 {@code SETTLED}：那一步要等 vB 的收款接上，钱够了才由收款动作推进。</p>
     */
    @Transactional
    public IssueResult issue(long elderId, long billId) {
        FeeBill bill = getOfElder(elderId, billId);
        String st = bill.getStatus();
        if ("CANCELLED".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "已作废的账单不能再出账：" + bill.getBillNo() + "（作废只由冲正产生，要改就重新出账成下一版）");
        }
        if ("SETTLED".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "已结清的账单不需要再出账：" + bill.getBillNo());
        }
        if ("ISSUED".equals(st)) {
            return new IssueResult(bill, true);
        }
        if (!"DRAFT".equals(st)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "只有草稿（DRAFT）账单可以出账：当前状态 " + (st == null ? "空" : st));
        }
        bill.setStatus("ISSUED");
        bill.setIssuedAt(LocalDateTime.now());
        feeBillMapper.updateById(bill);
        FeeBill fresh = feeBillMapper.selectById(bill.getId());
        fillItems(List.of(fresh));
        return new IssueResult(fresh, false);
    }

    /**
     * 冲正：给一张 {@code DRAFT}／{@code ISSUED} 的账单生成一张**负数红冲单**，原单置 {@code CANCELLED}。
     *
     * <p>三条口径（V13 迁移注释、契约与方案同一份）：</p>
     * <ol>
     *   <li>负数单：金额与全部明细取负，原单 + 冲正单 = 0，所以月度汇总的合计仍反映真实欠费，不需要特判；</li>
     *   <li>{@code CANCELLED} 只由冲正产生：不开放「草稿直接作废」，否则作废但无负数单会让合计虚高；</li>
     *   <li>冲正单不能再冲正（{@code correctionOf} 非空即拒绝）；要改金额就重新出账——v5.70 起 {@code generate} 会新建下一版正单（version 继续递增、单号带 {@code -C{version}}），不再返回那张已作废的。</li>
     * </ol>
     *
     * <p>幂等性靠状态而非请求号：同一张原单第二次冲正时已是 {@code CANCELLED} → 400，不会出第二张。</p>
     */
    @Transactional
    public ReverseResult reverse(long elderId, long billId, String reason) {
        requireElderInScope(elderId);
        long tid = TenantContext.requireTenantId();
        // v7.17：先锁原单行再读状态——两个请求同时冲同一张单时，后到的会在锁上等前一个提交，
        // 拿到锁后重读看到 CANCELLED → 400，不会出两张负数冲正单（原来只靠状态判、读到的是各自快照）。
        // 用 queryForList 而不是 queryForObject：账单不存在时 queryForObject 会抛 EmptyResultDataAccessException（500），
        // 而这里要的是「锁不到行 → 后面 selectById 为 null → 照原逻辑 404」。
        jdbc.queryForList("select id from fee_bills where tenant_id = ? and id = ? for update", Long.class, tid, billId);
        FeeBill src = feeBillMapper.selectById(billId);
        if (src == null || src.getElderId() == null || src.getElderId() != elderId) {
            throw new BizException(ErrorCode.NOT_FOUND, "账单不存在：" + billId);
        }
        if (src.getCorrectionOf() != null) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "冲正单本身不能再冲正（它就是一张负数单）：" + src.getBillNo());
        }
        if (!"DRAFT".equals(src.getStatus()) && !"ISSUED".equals(src.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "只有草稿（DRAFT）或已出账（ISSUED）的账单可以冲正；当前状态 " + src.getStatus());
        }

        // v5.80：先冲钱、再冲账（§4.92）。账单上挂着有效收款时不许直接冲正——
        // 否则负数冲正单会把「欠费」冲回去，而那笔钱还记在一张 CANCELLED 的账单上，成了无主收款。
        // v7.17：这里换成锁定读而不是 sum()。sum 是普通 SELECT，在 REPEATABLE READ 下读的是事务快照——
        // 锁账单行之后、前一个事务刚提交的收款冲回它看不见，会把「钱已经冲干净的单」误判成「还挂着收款」而 400。
        List<BigDecimal> paidRows = jdbc.queryForList(
                "select amount from payments where tenant_id = ? and bill_id = ? "
                        + "and status = 'RECORDED' and reversal_of is null for update",
                BigDecimal.class, tid, src.getId());
        BigDecimal paid = BigDecimal.ZERO;
        for (BigDecimal a : paidRows) {
            paid = paid.add(a == null ? BigDecimal.ZERO : a);
        }
        if (paid != null && paid.compareTo(BigDecimal.ZERO) > 0) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "这张账单已经收了 " + paid.setScale(2, RoundingMode.HALF_UP)
                            + " 元，冲正账单前先把收款冲回（先冲钱、再冲账）");
        }

        int nextVersion = nextVersion(tid, elderId, src.getPeriod());
        String why = (reason == null || reason.isBlank()) ? "未填原因" : reason.trim();

        FeeBill rb = new FeeBill();
        rb.setTenantId(tid);
        rb.setElderId(elderId);
        rb.setPeriod(src.getPeriod());
        rb.setPeriodStart(src.getPeriodStart());
        rb.setPeriodEnd(src.getPeriodEnd());
        rb.setCareLevel(src.getCareLevel());
        rb.setStatus("DRAFT");
        rb.setCorrectionOf(src.getId());
        rb.setGeneratedBy(TenantContext.currentUserIdOrZero());
        rb.setNote("冲正 " + src.getBillNo() + "（原因：" + why + "）");
        rb.setAmount(BigDecimal.ZERO);
        // v7.17：版本号是「同账期 max(version) + 1」算出来的，两张不同的单在同一账期同时冲正会算出同一个号，
        // uniq_bill_period_version 会拒掉第二个（原来直接炸成 500）。重算一次再试，最多 3 次；
        // 重算值没变（对方还没提交）就自己 +1 越过它，避免拿同一个号死循环。
        for (int attempt = 1; ; attempt++) {
            rb.setId(null);
            rb.setVersion(nextVersion);
            rb.setBillNo("FY" + src.getPeriod().replace("-", "") + "-E" + elderId + "-R" + nextVersion);
            try {
                feeBillMapper.insert(rb);
                break;
            } catch (DuplicateKeyException dup) {
                if (attempt >= 3) {
                    throw new BizException(ErrorCode.PARAM_INVALID,
                            "冲正单号重复（同一账期有别的单在同时冲正）：" + rb.getBillNo() + "，请重试一次");
                }
                int again = nextVersion(tid, elderId, src.getPeriod());
                nextVersion = Math.max(again, nextVersion + 1);
            }
        }

        // 明细取负：原单有什么就冲什么（code 不变，remark 带原单号）；原单没明细时按合计记一条整单冲正
        BigDecimal sum = BigDecimal.ZERO;
        List<BillItem> srcItems = billItemMapper.selectList(new LambdaQueryWrapper<BillItem>()
                .eq(BillItem::getBillId, src.getId())
                .orderByAsc(BillItem::getId));
        if (srcItems.isEmpty()) {
            BillItem it = item(rb, "REVERSE", "整单冲正",
                    (src.getAmount() == null ? BigDecimal.ZERO : src.getAmount()).negate(),
                    "原单无明细，按合计冲正");
            billItemMapper.insert(it);
            sum = sum.add(it.getAmount());
        } else {
            for (BillItem s : srcItems) {
                BillItem it = new BillItem();
                it.setTenantId(tid);
                it.setBillId(rb.getId());
                it.setItemCode(s.getItemCode());
                it.setItemName(s.getItemName());
                it.setUnit(s.getUnit());
                it.setQuantity(s.getQuantity() == null ? BigDecimal.ONE : s.getQuantity());
                it.setUnitPrice(s.getUnitPrice() == null ? BigDecimal.ZERO : s.getUnitPrice().negate());
                it.setAmount(s.getAmount() == null ? BigDecimal.ZERO : s.getAmount().negate());
                it.setRemark("冲正：" + (s.getRemark() == null ? "" : s.getRemark()));
                billItemMapper.insert(it);
                sum = sum.add(it.getAmount());
            }
        }
        rb.setAmount(sum.setScale(2, RoundingMode.HALF_UP));
        feeBillMapper.updateById(rb);

        // 原单置 CANCELLED，note 记清冲正去向（VARCHAR(512) 有上限，超长截断而不是报错）
        String base = src.getNote() == null ? "" : src.getNote().trim();
        String appended = (base.isEmpty() ? "" : base + "；") + "已冲正 → " + rb.getBillNo() + "（原因：" + why + "）";
        src.setStatus("CANCELLED");
        src.setNote(appended.length() > 512 ? appended.substring(0, 512) : appended);
        feeBillMapper.updateById(src);

        FeeBill freshRb = feeBillMapper.selectById(rb.getId());
        fillItems(List.of(freshRb));
        FeeBill freshSrc = feeBillMapper.selectById(src.getId());
        return new ReverseResult(freshRb, freshSrc);
    }

    /** 正单号：第 1 版沿用 {@code FY{YYYYMM}-E{elderId}}（不改历史数据），第 2 版起加 {@code -C{version}} 以免与冲正单号撞 */
    private static String billNo(YearMonth ym, long elderId, int version) {
        String base = "FY" + ym.toString().replace("-", "") + "-E" + elderId;
        return version == 1 ? base : base + "-C" + version;
    }

    /** 同账期下一个可用的 version：正单与冲正单共用一个递增序列（从 1 起，max+1） */
    private int nextVersion(long tid, long elderId, String period) {
        Integer max = jdbc.queryForObject(
                "select coalesce(max(version), 0) from fee_bills where tenant_id = ? and elder_id = ? and period = ?",
                Integer.class, tid, elderId, period);
        return (max == null ? 0 : max) + 1;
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
     * v5.81 起「已出账／已收」拆成两个数（§4.92 的 vC）：
     * {@code amount} = 应收（DRAFT/ISSUED/SETTLED 都按账单金额算，含负数冲正单），
     * {@code receivedAmount} = 这些账单上的「有效收款」（{@code status=RECORDED 且 reversal_of 为空}，冲回单不进），
     * {@code outstandingAmount} = 应收 − 已收。分组行（{@code byOrg} / {@code byCareLevel}）也各带一个 {@code received}，
     * 两组相加都等于顶层 {@code receivedAmount} —— 与 {@code amount} 的自洽性同一套判据。
     *
     * <p>孤儿账单（档案已删、账还在）的收款同样不进合计：归属判不了，钱也不能替它猜一个院区。
     * 这条会让「已收」看起来比银行流水少，{@code statusNote} 里必须写明，别让财务拿它当对账单。</p>
     */
    public Summary summary(String rawPeriod) {
        return summary(rawPeriod, null, null);
    }

    /**
     * v7.14：按经手人筛（{@code operator}），筛法同 v7.11／v7.12——<b>筛完再统计</b>。
     *
     * <p>只保留该经手人名下的有效凭证（{@code status=RECORDED 且 reversal_of 为空}，含退款负数单），
     * 于是「已收」、按院区／按护理档的 {@code received}、按经手人分组全部基于筛后的这一批钱，
     * 各处相加仍等于顶层 {@code receivedAmount}。{@code __none__} 只看没记操作人的凭证；
     * 空／纯空白等于不筛；不存在的名字回 0 笔、不报错（同 v7.11）。</p>
     *
     * <p><b>筛人只收窄收款，不收窄账单</b>：账单上没有「经手人」这个字段（账单是应收，钱才认人），
     * 所以应收、账单张数、老人数仍是范围内全部；{@code outstandingAmount} = 全部应收 − 此人收的钱，
     * 对单人看就是「这个人还差多少才补齐」。这条写进 {@code statusNote}，别让人拿它当「此人欠款」。</p>
     */
    public Summary summary(String rawPeriod, String rawOperator) {
        return summary(rawPeriod, rawOperator, null);
    }

    /**
     * v7.15：再加一层「只看某个院区」（{@code orgFilter}）。<b>语义与按经手人筛相反</b>——院区是
     * <b>账单上的属性</b>（{@code org_id} 优先、为空按当前床位推导，同详情／报表的 {@code orgIdOf}），
     * 所以筛院区是<b>账和钱一起收窄</b>：应收、账单张数、老人数、已收、按院区／按护理档／按经手人都只剩
     * 这个院区那一份，未收 = 该院区应收 − 该院区已收（仍是「这个院区还差多少」）。
     * 两层可叠加（先院区、再经手人）：叠加时按经手人那段只算该院区的凭证。
     * 传了范围外／不存在的院区不报错、整表回 0 行——与 {@code PaymentService#flow} 的 {@code orgId} 同一口径。
     */
    public Summary summary(String rawPeriod, String rawOperator, Long orgFilter) {
        long tid = TenantContext.requireTenantId();
        YearMonth ym = (rawPeriod == null || rawPeriod.isBlank()) ? YearMonth.now() : parsePeriod(rawPeriod);
        DataScope scope = scopeService.current();
        String opFilter = normalizeOperator(rawOperator);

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
        BigDecimal received = BigDecimal.ZERO;
        // v7.13：一次拿明细，既算每张单的净收款，也留给按经手人分组——同一条 SQL 判据
        // v7.14：筛了经手人就先收窄明细，后面每一处统计都吃这一份，不另算第二套
        Map<Long, List<PayLine>> payLines = filterByOperator(payLinesByBill(tid, bills), opFilter);
        Map<Long, BigDecimal> paidOfBill = new HashMap<>();
        payLines.forEach((billId, lines) -> {
            BigDecimal sum = BigDecimal.ZERO;
            for (PayLine l : lines) {
                sum = sum.add(l.amount());
            }
            paidOfBill.put(billId, sum);
        });
        Map<Long, Agg> byOrg = new HashMap<>();      // HashMap 允许一个 null key = 租户公共池
        Map<String, Agg> byLevel = new HashMap<>();
        Set<Long> inScopeBills = new HashSet<>();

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
            // v7.15：院区在账上，筛院区是账和钱一起收窄（与筛经手人相反：账单不认人、钱才认人）
            if (orgFilter != null && !Objects.equals(orgFilter, orgId)) {
                continue;
            }
            BigDecimal amt = b.getAmount() == null ? BigDecimal.ZERO : b.getAmount();
            BigDecimal paid = paidOfBill.getOrDefault(b.getId(), BigDecimal.ZERO);
            String level = FeeRule.normalize(b.getCareLevel());
            billCount++;
            amount = amount.add(amt);
            received = received.add(paid);
            if (eid != null) {
                eldersInScope.add(eid);
            }
            byOrg.computeIfAbsent(orgId, k -> new Agg()).add(eid, amt, paid);
            byLevel.computeIfAbsent(level, k -> new Agg()).add(eid, amt, paid);
            inScopeBills.add(b.getId());
        }

        // v7.13 按经手人：只算**范围内**账单上的凭证（null key = 没记操作人，排最后）
        Map<String, CollectorAgg> byOp = new HashMap<>();
        for (Long bid : inScopeBills) {
            for (PayLine l : payLines.getOrDefault(bid, List.of())) {
                CollectorAgg a = byOp.computeIfAbsent(l.operatorName(), k -> new CollectorAgg());
                a.payments++;
                a.amount = a.amount.add(l.amount());
                if (l.amount().signum() < 0) {
                    a.refunded = a.refunded.add(l.amount().negate());
                }
            }
        }
        List<CollectorRow> opRows = new ArrayList<>();
        for (Map.Entry<String, CollectorAgg> e : byOp.entrySet()) {
            opRows.add(new CollectorRow(e.getKey().isEmpty() ? null : e.getKey(), e.getValue().payments,
                    e.getValue().amount.setScale(2, RoundingMode.HALF_UP),
                    e.getValue().refunded.setScale(2, RoundingMode.HALF_UP)));
        }
        opRows.sort(Comparator.comparing((CollectorRow r) -> r.operator() == null)
                .thenComparing(CollectorRow::amount, Comparator.reverseOrder())
                .thenComparing(r -> r.operator() == null ? "" : r.operator()));

        Map<Long, String> orgNames = orgNames(tid, byOrg.keySet().stream()
                .filter(Objects::nonNull).collect(Collectors.toList()));

        // v7.15：筛的那个院区可能一张单都没有（范围外／不存在／这个账期没出账），名字单独查一次，
        // 别指望 byOrg 里有它——回显的 id 和名字必须是用户传进来的那个，不能因为没数据就变成 null
        String orgFilterName = orgFilter == null ? null
                : orgNameOf(orgFilter, orgNamesFor(List.of(orgFilter)));

        List<SummaryRow> orgRows = new ArrayList<>();
        for (Map.Entry<Long, Agg> e : byOrg.entrySet()) {
            Long orgId = e.getKey();
            String name = orgId == null ? "公共池（未指定院区）"
                    : orgNames.getOrDefault(orgId, "院区 #" + orgId);
            orgRows.add(new SummaryRow(orgId, name, e.getValue().elders.size(), e.getValue().bills,
                    e.getValue().amount.setScale(2, RoundingMode.HALF_UP),
                    e.getValue().received.setScale(2, RoundingMode.HALF_UP)));
        }
        orgRows.sort(Comparator
                .comparing((SummaryRow r) -> r.orgId() == null)                  // 公共池排最后
                .thenComparing(SummaryRow::amount, Comparator.reverseOrder())); // 钱多的排前面

        List<LevelRow> levelRows = new ArrayList<>();
        for (String level : CARE_LEVEL_ORDER) {
            Agg a = byLevel.get(level);
            if (a != null) {
                levelRows.add(new LevelRow(level, a.elders.size(), a.bills,
                        a.amount.setScale(2, RoundingMode.HALF_UP),
                        a.received.setScale(2, RoundingMode.HALF_UP)));
            }
        }
        // 以后归并值若超出这六档，也不能静默丢掉：排在最后原样列出
        for (Map.Entry<String, Agg> e : byLevel.entrySet()) {
            if (!CARE_LEVEL_ORDER.contains(e.getKey())) {
                levelRows.add(new LevelRow(e.getKey(), e.getValue().elders.size(),
                        e.getValue().bills, e.getValue().amount.setScale(2, RoundingMode.HALF_UP),
                        e.getValue().received.setScale(2, RoundingMode.HALF_UP)));
            }
        }

        return new Summary(ym.toString(), ym.atDay(1), ym.atEndOfMonth(),
                eldersInScope.size(), billCount, amount.setScale(2, RoundingMode.HALF_UP),
                received.setScale(2, RoundingMode.HALF_UP),
                amount.subtract(received).setScale(2, RoundingMode.HALF_UP), orphanBills,
                "三个数是同一批账单的三种说法：应收 = 已出账账单金额之和（草稿、已出账、已结清都算，含负数冲正单）；已收 = 这些账单上「有效收款」之和（冲回单不进合计）；未收 = 应收 − 已收。被冲正的账单（CANCELLED）与负数冲正单相加为 0，所以应收仍是真实欠费口径；孤儿账单（档案已删、账还在）单独计数，它的钱既不进应收、也不进已收——拿这张表当收银对账单之前先看这一条。按经手人那一段是同一批钱：净额相加等于上面的「已收」，退款的负数记在 refunded 列（谁退的看得到），没记操作人的凭证单独一桶排最后、不冒充某个真人"
                        + (opFilter == null ? "" : "本次按经手人筛了「" + displayOperator(opFilter)
                        + "」：账单不认人、钱才认人，所以应收、账单张数、老人数仍是范围内全部账单，只有「已收」以及按院区／按护理档的已收合计换成这个人的凭证，未收 = 全部应收 − 此人收款，别当成此人欠款")
                        + (orgFilter == null ? "" : "本次只看院区「" + orgFilterName
                        + "」：院区是账单上的属性，所以应收、账单张数、老人数、已收一起收窄到这个院区，各分组相加仍等于顶层；未收 = 该院区应收 − 该院区已收。"
                        + "该院区不在你的数据范围、或者这个账期没有它的账单时，整表回 0 行（不报错，回显的院区仍是传进来的那个）"),
                "只统计你数据范围内的院区与老人，公共池一并计入；范围外的院区不会出现在这张表里",
                FeeRule.RULE,
                orgRows, levelRows, opRows, opFilter, orgFilter, orgFilterName,
                "想多出几个人的账，去「长者档案」逐人出账；这张表只读，不会帮你生成账单");
    }

    /**
     * 七桶固定顺序（v6.8 把原来的「未到期」一档拆成三档）：先按「还没到期」从近到远，再按逾期从短到长。
     *
     * <p>为什么拆：只有「未到期」一档时，财务看不出「谁下周就该交钱了」——而这才是到期前该做的事。
     * 拆完仍是同一批单，只是分档更细；等式（Σ桶 = totals + overpaid）不变。</p>
     */
    private static final List<String> AGING_BUCKETS = List.of(
            "NOT_DUE_7", "NOT_DUE_8_30", "NOT_DUE_31P", "D0_30", "D31_60", "D61_90", "D90P");

    private static String agingBucketLabel(String code) {
        return switch (code) {
            case "NOT_DUE_7" -> "7 天内到期";
            case "NOT_DUE_8_30" -> "8–30 天到期";
            case "NOT_DUE_31P" -> "30 天以上到期";
            case "D0_30" -> "0–30 天";
            case "D31_60" -> "31–60 天";
            case "D61_90" -> "61–90 天";
            default -> "90 天以上";
        };
    }

    /**
     * 「到期还有几天 / 欠了多久」的桶：以 {@code period_end}（账期最后一天＝到期日）到 {@code asOf} 的天数算。
     *
     * <p>未到期按剩余天数分三档：还剩 1–7 天（该提醒了）／8–30 天／31 天以上。
     * 到期日当天（天数 = 0）算逾期第 0 天、进 {@code D0_30}，但不进催收清单（付款期限是到期日当天结束）。</p>
     *
     * <p>没有 {@code period_end} 的单放进「30 天以上到期」而不是 0–30：算不出天数就不编一个天数；
     * 放最宽的一档是因为这种单本不该存在（出账必带到期日），宁可不出现在「该催」的名单里。</p>
     */
    private static String agingBucketOf(LocalDate asOf, LocalDate periodEnd) {
        if (periodEnd == null) {
            return "NOT_DUE_31P";
        }
        long days = ChronoUnit.DAYS.between(periodEnd, asOf);
        if (days <= -31) {
            return "NOT_DUE_31P";
        }
        if (days <= -8) {
            return "NOT_DUE_8_30";
        }
        if (days < 0) {
            return "NOT_DUE_7";
        }
        if (days <= 30) {
            return "D0_30";
        }
        if (days <= 60) {
            return "D31_60";
        }
        if (days <= 90) {
            return "D61_90";
        }
        return "D90P";
    }

    /** 档案姓名（催收清单用）：一次查回，查不到就 null，不编「未知老人」 */
    private Map<Long, String> elderNames(long tid, List<Long> elderIds) {
        Map<Long, String> names = new HashMap<>();
        if (elderIds.isEmpty()) {
            return names;
        }
        String ph = elderIds.stream().map(i -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[elderIds.size() + 1];
        args[0] = tid;
        for (int i = 0; i < elderIds.size(); i++) {
            args[i + 1] = elderIds.get(i);
        }
        for (Map<String, Object> r : jdbc.queryForList(
                "select id, name from elderly_profiles where tenant_id = ? and id in (" + ph + ") and deleted_at is null",
                args)) {
            Object id = r.get("id");
            Object name = r.get("name");
            if (id instanceof Number n) {
                names.put(n.longValue(), name == null ? null : name.toString());
            }
        }
        return names;
    }

    private static BigDecimal scale(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 应收账款账龄（v6.5，只读）：把「还没收到的钱」按欠了多久分桶。
     *
     * <p>与 {@link #summary(String)} 的差别只有一条口径：这里**只认 {@code status='ISSUED'}（已出账）**。
     * 草稿还没出账、谈不上逾期；{@code CANCELLED} 的原单已被负数冲正单抵掉，不能再算一次应收。
     * 负数冲正单在冲正后是 {@code DRAFT}，被重出成 {@code ISSUED} 时才进本表——那时的它就是一张负应收。</p>
     *
     * <p>三个口径写在响应里，直接决定这张表怎么读：① 账龄桶**只含仍有未收余额的单**——已结清的单
     * 没有账龄意义，只在 {@code totals} 里计数；② 单张账单「已收 > 应收」（多收）不进账龄、也不摊到院区，
     * 单独计入 {@code overpaid}——多收是待退的钱，混进「谁欠多久」会把账龄表读歪；③ 未到期不算逾期。
     * 孤儿账单（档案已删、账还在）同 summary：单独计数，钱不进来。</p>
     *
     * <p>不挂 {@code @Audit}：与 {@code /summary} 同一条线（页面刷新会打很多次），导出才写。</p>
     *
     * <p>v6.6 补一件催收真正用得上东西：{@code worstOffenders}——**只列已过期且仍有未收的单**，
     * 按逾期天数降序（同天数按未收金额降序），取前 {@code topN} 条（默认 20）。未到期的单不进这个清单：
     * 「还没到日子」不该出现在催收名单里。{@code offenderBills} 报截断前的总张数，界面据此写「共 N 张，这里显示前 20 张」，
     * 不让人以为只有 20 个人欠钱。</p>
     *
     * @param rawAsOf 观察日（{@code yyyy-MM-dd}，缺省今天）；给它是为了让冒烟能复现「40 天前欠着」
     * @param topN    催收清单最多几条（1..100，默认 20）；范围校验在控制层
     */
    @Transactional(readOnly = true)
    public AgingResult aging(String rawAsOf, int topN) {
        long tid = TenantContext.requireTenantId();
        LocalDate asOf;
        try {
            asOf = (rawAsOf == null || rawAsOf.isBlank()) ? LocalDate.now() : LocalDate.parse(rawAsOf.trim());
        } catch (DateTimeParseException bad) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "asOf 要写成 2026-12-29 这样的日期（收到 " + rawAsOf + "）");
        }
        DataScope scope = scopeService.current();

        List<FeeBill> bills = feeBillMapper.selectList(new LambdaQueryWrapper<FeeBill>()
                .eq(FeeBill::getStatus, "ISSUED")
                .orderByAsc(FeeBill::getId));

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

        Map<Long, BigDecimal> paidOfBill = receivedByBill(tid, bills);

        int billCount = 0;
        int orphanBills = 0;
        int overpaidBills = 0;
        BigDecimal amount = BigDecimal.ZERO;
        BigDecimal received = BigDecimal.ZERO;
        BigDecimal overpaidAmount = BigDecimal.ZERO;
        Set<Long> eldersAll = new HashSet<>();
        Map<String, Agg> byBucket = new LinkedHashMap<>();
        Map<Long, Agg> byOrg = new HashMap<>();
        Map<String, Agg> byLevel = new HashMap<>();
        Map<Long, Map<String, Agg>> byOrgBucket = new HashMap<>();   // v7.0 院区 × 桶交叉
        List<AgingOffender> expired = new ArrayList<>();
        List<AgingDue> upcoming = new ArrayList<>();
        List<AgingOverpaidBill> refunds = new ArrayList<>();   // v7.2 多收待退清单（收齐姓名/院区前先占位）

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
            BigDecimal paid = paidOfBill.getOrDefault(b.getId(), BigDecimal.ZERO);
            BigDecimal outstanding = amt.subtract(paid);
            billCount++;
            amount = amount.add(amt);
            received = received.add(paid);
            if (eid != null) {
                eldersAll.add(eid);
            }
            if (outstanding.signum() < 0) {
                overpaidBills++;
                overpaidAmount = overpaidAmount.add(outstanding.abs());
                // v7.2 多收是「要退给某个具体人的钱」：只报张数和金额，等于只说「有人多交了」
                if (eid != null) {
                    refunds.add(new AgingOverpaidBill(eid, null, orgId, null, b.getBillNo(), b.getPeriod(),
                            b.getPeriodEnd() == null ? null : b.getPeriodEnd().toString(),
                            scale(amt), scale(paid), scale(outstanding.abs())));
                }
                continue;
            }
            if (outstanding.signum() == 0) {
                continue;   // 已结清：只在 totals 里计数，不进账龄、不进分组
            }
            String bucket = agingBucketOf(asOf, b.getPeriodEnd());
            byBucket.computeIfAbsent(bucket, k -> new Agg()).add(eid, amt, paid);
            byOrg.computeIfAbsent(orgId, k -> new Agg()).add(eid, amt, paid);
            byOrgBucket.computeIfAbsent(orgId, k -> new HashMap<>())
                    .computeIfAbsent(bucket, k -> new Agg()).add(eid, amt, paid);
            byLevel.computeIfAbsent(FeeRule.normalize(b.getCareLevel()), k -> new Agg()).add(eid, amt, paid);
            // 催收清单只要「已经过了到期日还欠着」的：到期日当天与未到期都不算逾期，不进名单
            long rawDays = b.getPeriodEnd() == null ? 0 : ChronoUnit.DAYS.between(b.getPeriodEnd(), asOf);
            if (eid != null && rawDays > 0) {
                expired.add(new AgingOffender(eid, null, orgId, null, b.getBillNo(), b.getPeriod(),
                        b.getPeriodEnd() == null ? null : b.getPeriodEnd().toString(),
                        scale(outstanding), rawDays, bucket));
            }
            // 到期提醒只要「7 天内到期」那一档：这是到期前唯一来得及做事的窗口
            if (eid != null && "NOT_DUE_7".equals(bucket)) {
                upcoming.add(new AgingDue(eid, null, orgId, null, b.getBillNo(), b.getPeriod(),
                        b.getPeriodEnd() == null ? null : b.getPeriodEnd().toString(),
                        scale(outstanding), -rawDays, bucket));
            }
        }

        List<AgingBucket> buckets = new ArrayList<>();
        for (String code : AGING_BUCKETS) {
            Agg a = byBucket.get(code);
            buckets.add(new AgingBucket(code, agingBucketLabel(code),
                    a == null ? 0 : a.bills, a == null ? 0 : a.elders.size(),
                    scale(a == null ? BigDecimal.ZERO : a.amount),
                    scale(a == null ? BigDecimal.ZERO : a.received),
                    scale(a == null ? BigDecimal.ZERO : a.amount.subtract(a.received))));
        }

        // 院区名要查的 id 不能只取 byOrg：多收单不进账龄分组，只出现在 overpaidBills 里，
        // 漏掉它的院区就会把「示范养老机构-二院区」退化成「院区 #4」——同一张表两种写法。
        List<Long> nameOrgIds = new ArrayList<>(byOrg.keySet());
        for (AgingOverpaidBill r : refunds) {
            nameOrgIds.add(r.orgId());
        }
        Map<Long, String> orgNames = orgNames(tid, nameOrgIds.stream()
                .filter(Objects::nonNull).distinct().collect(Collectors.toList()));
        List<AgingGroup> orgRows = new ArrayList<>();
        for (Map.Entry<Long, Agg> e : byOrg.entrySet()) {
            Long orgId = e.getKey();
            String name = orgId == null ? "公共池（未指定院区）"
                    : orgNames.getOrDefault(orgId, "院区 #" + orgId);
            Agg a = e.getValue();
            orgRows.add(new AgingGroup(orgId == null ? "pool" : String.valueOf(orgId), name,
                    a.bills, a.elders.size(), scale(a.amount), scale(a.received),
                    scale(a.amount.subtract(a.received))));
        }
        orgRows.sort(Comparator.comparing((AgingGroup g) -> "pool".equals(g.key()))
                .thenComparing(AgingGroup::outstanding, Comparator.reverseOrder()));

        // v7.0 院区 × 桶交叉：每个院区都给出七桶，0 张的桶也给 0——「我这院区 90 天以上一张没有」本身就是结论。
        // 单元复用 AgingBucket（同一套 code/label/顺序），界面不用学第二套桶；顺序跟 byOrg 走（公共池最后）。
        List<AgingOrgBucket> orgBucketRows = new ArrayList<>();
        for (AgingGroup g : orgRows) {
            Map<String, Agg> cellsOfOrg = byOrgBucket.get("pool".equals(g.key()) ? null : Long.valueOf(g.key()));
            List<AgingBucket> cells = new ArrayList<>();
            for (String code : AGING_BUCKETS) {
                Agg a = cellsOfOrg == null ? null : cellsOfOrg.get(code);
                cells.add(new AgingBucket(code, agingBucketLabel(code),
                        a == null ? 0 : a.bills, a == null ? 0 : a.elders.size(),
                        scale(a == null ? BigDecimal.ZERO : a.amount),
                        scale(a == null ? BigDecimal.ZERO : a.received),
                        scale(a == null ? BigDecimal.ZERO : a.amount.subtract(a.received))));
            }
            orgBucketRows.add(new AgingOrgBucket(g.key(), g.name(), cells));
        }

        List<AgingGroup> levelRows = new ArrayList<>();
        for (String level : CARE_LEVEL_ORDER) {
            Agg a = byLevel.get(level);
            if (a != null) {
                levelRows.add(new AgingGroup(level, level, a.bills, a.elders.size(),
                        scale(a.amount), scale(a.received), scale(a.amount.subtract(a.received))));
            }
        }
        for (Map.Entry<String, Agg> e : byLevel.entrySet()) {
            if (!CARE_LEVEL_ORDER.contains(e.getKey())) {
                Agg a = e.getValue();
                levelRows.add(new AgingGroup(e.getKey(), e.getKey(), a.bills, a.elders.size(),
                        scale(a.amount), scale(a.received), scale(a.amount.subtract(a.received))));
            }
        }

        // 催收清单越久越靠前（逾期天数降序）；到期提醒越快到期越靠前（剩余天数升序）——两者正好反向
        expired.sort(Comparator.comparingLong(AgingOffender::daysPastDue).reversed()
                .thenComparing(AgingOffender::outstanding, Comparator.reverseOrder())
                .thenComparingLong(AgingOffender::elderId));
        upcoming.sort(Comparator.comparingLong(AgingDue::daysUntilDue)
                .thenComparing(AgingDue::outstanding, Comparator.reverseOrder())
                .thenComparingLong(AgingDue::elderId));
        int offenderBills = expired.size();
        // 多收清单：多收得多的先退（金额降序），同额按老人 id、单号定序；不截断——要退的钱漏一个人就是漏一个人
        refunds.sort(Comparator.comparing(AgingOverpaidBill::overpaid).reversed()
                .thenComparingLong(AgingOverpaidBill::elderId)
                .thenComparing(AgingOverpaidBill::billNo));

        List<Long> nameIds = new ArrayList<>();
        for (AgingOffender o : expired) {
            nameIds.add(o.elderId());
        }
        for (AgingDue d : upcoming) {
            nameIds.add(d.elderId());
        }
        for (AgingOverpaidBill r : refunds) {
            nameIds.add(r.elderId());
        }
        Map<Long, String> elderNames = new HashMap<>();
        if (!nameIds.isEmpty()) {
            elderNames = elderNames(tid, nameIds.stream().distinct().collect(Collectors.toList()));
        }

        List<AgingOffender> worst = new ArrayList<>();
        int limit = Math.min(topN, offenderBills);
        for (int i = 0; i < limit; i++) {
            AgingOffender o = expired.get(i);
            worst.add(new AgingOffender(o.elderId(), elderNames.getOrDefault(o.elderId(), null),
                    o.orgId(), orgNameOf(o.orgId(), orgNames), o.billNo(), o.period(), o.periodEnd(),
                    o.outstanding(), o.daysPastDue(), o.bucket()));
        }
        List<AgingDue> dueSoon = new ArrayList<>();
        for (AgingDue d : upcoming) {
            dueSoon.add(new AgingDue(d.elderId(), elderNames.getOrDefault(d.elderId(), null),
                    d.orgId(), orgNameOf(d.orgId(), orgNames), d.billNo(), d.period(), d.periodEnd(),
                    d.outstanding(), d.daysUntilDue(), d.bucket()));
        }

        List<AgingOverpaidBill> overpaidRows = new ArrayList<>();
        for (AgingOverpaidBill r : refunds) {
            overpaidRows.add(new AgingOverpaidBill(r.elderId(), elderNames.getOrDefault(r.elderId(), null),
                    r.orgId(), orgNameOf(r.orgId(), orgNames), r.billNo(), r.period(), r.periodEnd(),
                    r.amount(), r.received(), r.overpaid()));
        }

        return new AgingResult(asOf.toString(), "periodEnd", "ISSUED",
                buckets, orgRows, orgBucketRows, levelRows,
                new Overpaid(overpaidBills, scale(overpaidAmount)),
                overpaidRows,
                dueSoon, worst, offenderBills,
                new AgingTotals(billCount, scale(amount), scale(received), scale(amount.subtract(received))),
                "三个口径：① 账龄桶只含仍有未收余额的单，已结清的单只在 totals 计数；② 只认已出账（ISSUED）——"
                        + "草稿未到期、CANCELLED 原单已被负数单抵掉；③ 单张多收（已收 > 应收）不进账龄，单独计入 overpaid"
                        + "（多收是待退的钱）。孤儿账单单独计数，钱既不进应收也不进已收。"
                        + "worstOffenders 只列已过期（过了到期日）且仍有未收的单，按逾期天数降序取前 topN 条；"
                        + "offenderBills 是截断前的总张数；"
                        + "dueSoon 只列 7 天内到期（还剩 1–7 天）且仍有未收的单，按剩余天数升序、不截断"
                        + "——快到期被 topN 藏起来比欠款更危险；"
                        + "byOrgBucket 把七桶摊到每个院区（0 张的桶也给 0），各行相加 = 该院区合计 = 七桶之和；"
                        + "worstOffenders 与 dueSoon 每行都带 orgId/orgName（公共池 orgId 为 null），便于按院区分派；"
                        + "overpaidBills 只列有档案的多收单（要退给谁、退多少），按多收金额降序、不截断；没有档案的多收单只计入 overpaid 的张数与金额",
                "只统计你数据范围内的院区与老人，公共池一并计入；范围外的院区不会出现在这张表里",
                "这张表只读：要收钱去「收款流水」，要改账去「费用账单」冲正重出");
    }

    /** 院区名兜底（v7.1）：公共池给固定串、查不到给「院区 #id」——与 {@code byOrg} 同一套规则，不另发明第三种写法 */
    private static String orgNameOf(Long orgId, Map<Long, String> orgNames) {
        if (orgId == null) {
            return "公共池（未指定院区）";
        }
        return orgNames.getOrDefault(orgId, "院区 #" + orgId);
    }

    /**
     * 账龄导出 CSV（v6.7）：把 {@link #aging} 摊成一张能直接拿去催收 / 对账的表。
     *
     * <p>为什么不另写一套聚合：与 {@link #summaryCsv} 同一条规矩——**导出与页面必须是同一份计算**。
     * 页面上七个桶的数与导出的一分不差，否则催收时打电话的人和表上的人对不上。这里直接复用
     * {@link #aging}，只做「摊平成 CSV」。段：表头口径（观察日／只认 ISSUED／范围／逾期定义）→ 合计 →
     * 七桶（v6.8 起：未到期三档 + 逾期四档）→ 按院区 → 按院区×桶（v7.0，每院区七行、0 张也打）
     * → 按护理档 → 到期提醒（v6.9，不截断；v7.1 起两段名单都带「院区」列）
     * → 多收（v7.2 起汇总行之后跟一张「要退给谁」的明细）→ 催收清单（含「共 N 张，这里显示前 M 张」）。</p>
     *
     * <p>合计行的老人数留空：七个桶的老人数是各桶独立去重，同一老人跨两个桶会被数两次，
     * 相加不等于全租户老人数——留空比写一个错数诚实。金额两位小数纯数字，不加千分位。BOM 由控制层加。</p>
     */
    public CsvSheet agingCsv(String rawAsOf, int topN) {
        AgingResult a = aging(rawAsOf, topN);
        StringBuilder sb = new StringBuilder();
        sb.append("观察日,").append(csvCell(a.asOf())).append('\n');
        sb.append("口径,").append(csvCell("只认 " + a.countedStatus()
                + "（草稿还没到期、CANCELLED 的原单已被负数冲正单抵掉）；账龄按到期日到观察日的天数分桶；"
                + "账龄桶只含仍有未收余额的单，已结清的单只在合计里计数；"
                + "单张多收（已收 > 应收）不进账龄，单独列在「多收」段")).append('\n');
        sb.append("范围,").append(csvCell(a.scopeNote())).append('\n');
        sb.append("逾期定义,").append(csvCell("已过期 = 观察日已经过了到期日；到期日当天不算逾期，不进催收清单")).append('\n');
        sb.append('\n');
        sb.append("段,桶,名称,账单张数,老人数,应收,已收,未收\n");
        int rows = 0;
        AgingTotals t = a.totals();
        sb.append("合计,,,").append(t.bills()).append(",,")
                .append(t.amount().toPlainString()).append(',').append(t.received().toPlainString()).append(',')
                .append(t.outstanding().toPlainString()).append('\n');
        rows++;
        for (AgingBucket b : a.buckets()) {
            sb.append("按桶,").append(csvCell(b.code())).append(',').append(csvCell(b.label())).append(',')
                    .append(b.bills()).append(',').append(b.elders()).append(',')
                    .append(b.amount().toPlainString()).append(',').append(b.received().toPlainString()).append(',')
                    .append(b.outstanding().toPlainString()).append('\n');
            rows++;
        }
        for (AgingGroup g : a.byOrg()) {
            sb.append("按院区,").append(csvCell(g.key())).append(',').append(csvCell(g.name())).append(',')
                    .append(g.bills()).append(',').append(g.elders()).append(',')
                    .append(g.amount().toPlainString()).append(',').append(g.received().toPlainString()).append(',')
                    .append(g.outstanding().toPlainString()).append('\n');
            rows++;
        }
        for (AgingOrgBucket ob : a.byOrgBucket()) {
            for (AgingBucket cell : ob.cells()) {
                sb.append("按院区×桶,").append(csvCell(cell.code())).append(',').append(csvCell(ob.name())).append(',')
                        .append(cell.bills()).append(',').append(cell.elders()).append(',')
                        .append(cell.amount().toPlainString()).append(',').append(cell.received().toPlainString()).append(',')
                        .append(cell.outstanding().toPlainString()).append('\n');
                rows++;
            }
        }
        for (AgingGroup g : a.byCareLevel()) {
            sb.append("按护理档,").append(csvCell(g.key())).append(',').append(csvCell(g.name())).append(',')
                    .append(g.bills()).append(',').append(g.elders()).append(',')
                    .append(g.amount().toPlainString()).append(',').append(g.received().toPlainString()).append(',')
                    .append(g.outstanding().toPlainString()).append('\n');
            rows++;
        }
        sb.append('\n');
        sb.append("到期提醒,").append(csvCell("共 " + a.dueSoon().size()
                + " 张（7 天内到期、仍有未收；按剩余天数升序，不截断）")).append('\n');
        sb.append("老人ID,老人姓名,院区,单号,账期,到期日,未收,剩余天数,桶\n");
        if (a.dueSoon().isEmpty()) {
            sb.append("（7 天内没有要到期的单）\n");
        } else {
            for (AgingDue d : a.dueSoon()) {
                sb.append(d.elderId()).append(',').append(csvCell(d.elderName())).append(',')
                        .append(csvCell(d.orgName())).append(',')
                        .append(csvCell(d.billNo())).append(',').append(csvCell(d.period())).append(',')
                        .append(csvCell(d.periodEnd())).append(',')
                        .append(d.outstanding().toPlainString()).append(',')
                        .append(d.daysUntilDue()).append(',').append(csvCell(d.bucket())).append('\n');
                rows++;
            }
        }
        sb.append('\n');
        sb.append("多收,账单张数,金额\n");
        sb.append("多收,").append(a.overpaid().bills()).append(',')
                .append(a.overpaid().amount().toPlainString()).append('\n');
        rows++;
        sb.append("老人ID,老人姓名,院区,单号,账期,到期日,应收,已收,多收\n");
        if (a.overpaidBills().isEmpty()) {
            sb.append("（没有多收待退的单）\n");
        } else {
            for (AgingOverpaidBill r : a.overpaidBills()) {
                sb.append(r.elderId()).append(',').append(csvCell(r.elderName())).append(',')
                        .append(csvCell(r.orgName())).append(',')
                        .append(csvCell(r.billNo())).append(',').append(csvCell(r.period())).append(',')
                        .append(csvCell(r.periodEnd())).append(',')
                        .append(r.amount().toPlainString()).append(',')
                        .append(r.received().toPlainString()).append(',')
                        .append(r.overpaid().toPlainString()).append('\n');
                rows++;
            }
        }
        sb.append('\n');
        sb.append("催收清单,").append(csvCell("共 " + a.offenderBills() + " 张，这里显示前 "
                + a.worstOffenders().size() + " 张（topN=" + topN + "）")).append('\n');
        sb.append("老人ID,老人姓名,院区,单号,账期,到期日,未收,逾期天数,桶\n");
        if (a.worstOffenders().isEmpty()) {
            sb.append("（没有已过期且未收的账单）\n");
        } else {
            for (AgingOffender o : a.worstOffenders()) {
                sb.append(o.elderId()).append(',').append(csvCell(o.elderName())).append(',')
                        .append(csvCell(o.orgName())).append(',')
                        .append(csvCell(o.billNo())).append(',').append(csvCell(o.period())).append(',')
                        .append(csvCell(o.periodEnd())).append(',')
                        .append(o.outstanding().toPlainString()).append(',')
                        .append(o.daysPastDue()).append(',').append(csvCell(o.bucket())).append('\n');
                rows++;
            }
        }
        sb.append('\n');
        sb.append("注,").append(csvCell(a.statusNote())).append('\n');
        sb.append("提示,").append(csvCell(a.hint())).append('\n');
        return new CsvSheet(sb.toString(), rows, "bill-aging-" + a.asOf().replace("-", "") + ".csv");
    }

    /**
     * 月度汇总导出 CSV（v5.82）：把 {@link #summary} 摊成一张能拿去对账的表。
     *
     * <p>为什么不另写一套聚合：导出与页面必须是**同一份计算**——页面上的应收／已收／未收与导出的
     * 一分不差，否则对完账永远对不上。这里直接复用 {@link #summary}，只做「摊平成 CSV」。</p>
     *
     * <p>表头区（口径／范围／孤儿／价目）原样带出，是为了让文件离开页面之后仍然自带边界：
     * 只拿到这个 CSV 的人也该知道「孤儿账单的钱既不在应收也不在已收」。金额一律两位小数纯数字串，
     * 不加千分位——否则 Excel 会把它当文本，求和全变 0。BOM 由控制层加。</p>
     */
    public CsvSheet summaryCsv(String rawPeriod) {
        return summaryCsv(rawPeriod, null, null);
    }

    public CsvSheet summaryCsv(String rawPeriod, String rawOperator) {
        return summaryCsv(rawPeriod, rawOperator, null);
    }

    /**
     * v7.14／v7.15：导出跟随两层筛选——仍是同一个 {@link #summary}，只在表头区「价目」后按筛选各多一行
     * 「筛选：经手人」「筛选：院区」；明细行数不手算，由 {@code X-Report-Rows} 直接报 sheet 自己数的行数。
     */
    public CsvSheet summaryCsv(String rawPeriod, String rawOperator, Long orgId) {
        Summary s = summary(rawPeriod, rawOperator, orgId);
        StringBuilder sb = new StringBuilder();
        sb.append("账期,").append(csvCell(s.period())).append('\n');
        sb.append("账期起止,").append(csvCell(s.periodStart() + " ~ " + s.periodEnd())).append('\n');
        sb.append("口径,").append(csvCell("应收 = 已出账账单金额之和（草稿、已出账、已结清都算，含负数冲正单）；"
                + "已收 = 有效收款之和（冲回单不进合计）；未收 = 应收 − 已收；"
                + "按经手人 = 上述同一批凭证按操作人分组的净额（相加等于已收，退款记负数）")).append('\n');
        sb.append("范围,").append(csvCell(s.scopeNote())).append('\n');
        sb.append("孤儿账单,").append(csvCell(s.orphanBills()
                + " 张（档案已删、账还在：钱既不进应收也不进已收）")).append('\n');
        sb.append("价目,").append(csvCell(s.priceRule())).append('\n');
        if (s.operator() != null) {
            sb.append("筛选：经手人,").append(csvCell(displayOperator(s.operator()))).append('\n');
        }
        if (s.orgId() != null) {
            sb.append("筛选：院区,").append(csvCell(s.orgId() + " " + s.orgName())).append('\n');
        }
        sb.append('\n');
        sb.append("段,键,名称,老人数,账单张数,应收,已收,未收\n");
        int rows = 0;
        sb.append("合计,,,").append(s.elderCount()).append(',').append(s.billCount()).append(',')
                .append(s.amount().toPlainString()).append(',').append(s.receivedAmount().toPlainString())
                .append(',').append(s.outstandingAmount().toPlainString()).append('\n');
        rows++;
        for (SummaryRow r : s.byOrg()) {
            sb.append("按院区,").append(csvCell(r.orgId())).append(',').append(csvCell(r.orgName())).append(',')
                    .append(r.elders()).append(',').append(r.bills()).append(',')
                    .append(r.amount().toPlainString()).append(',').append(r.received().toPlainString()).append(',')
                    .append(r.amount().subtract(r.received()).toPlainString()).append('\n');
            rows++;
        }
        for (LevelRow r : s.byCareLevel()) {
            sb.append("按护理档,,").append(csvCell(r.careLevel())).append(',')
                    .append(r.elders()).append(',').append(r.bills()).append(',')
                    .append(r.amount().toPlainString()).append(',').append(r.received().toPlainString()).append(',')
                    .append(r.amount().subtract(r.received()).toPlainString()).append('\n');
            rows++;
        }
        sb.append('\n');
        sb.append("按经手人（与「已收」同一批凭证；净额相加 = 已收，退款记负数）\n");
        sb.append("段,经手人,凭证笔数,净额,其中退款\n");
        for (CollectorRow r : s.byOperator()) {
            sb.append("按经手人,")
                    .append(csvCell(r.operator() == null ? "未记录（接口直调）" : r.operator())).append(',')
                    .append(r.payments()).append(',')
                    .append(r.amount().toPlainString()).append(',')
                    .append(r.refunded().toPlainString()).append('\n');
            rows++;
        }
        sb.append('\n');
        sb.append("注,").append(csvCell(s.statusNote())).append('\n');
        sb.append("提示,").append(csvCell(s.hint())).append('\n');
        String ym = s.period().replace("-", "");
        return new CsvSheet(sb.toString(), rows, "bill-summary-" + ym + ".csv");
    }

    /**
     * 这个月每张账单的有效收款合计（{@code status=RECORDED 且 reversal_of 为空}；没有收款的不在 map 里）。
     *
     * <p>一次 group by 拿齐，再在 Java 里按院区/护理档归集——与应收同一套「Java 逐条判范围」的走法，
     * 不把范围塞进聚合 SQL。判据与 {@code PaymentService#receivedOf} 一字不差：冲回单是负数凭证，
     * 进合计会让「冲回一笔 + 重收一笔」抵成 0。</p>
     */
    private Map<Long, BigDecimal> receivedByBill(long tid, List<FeeBill> bills) {
        Map<Long, BigDecimal> m = new HashMap<>();
        payLinesByBill(tid, bills).forEach((billId, lines) -> {
            BigDecimal sum = BigDecimal.ZERO;
            for (PayLine l : lines) {
                sum = sum.add(l.amount());
            }
            m.put(billId, sum);
        });
        return m;
    }

    /**
     * 本月每张账单上的**付款明细**（v7.13）：{@code status=RECORDED 且 reversal_of 为空}，
     * 一行一笔，带上经手人——汇总要按经手人分组，就得先有明细；同一条判据不能在两处各写一遍。
     *
     * <p>退款的负数单也在这批里（它是「RECORDED 且非冲回单」），所以按经手人合计的
     * 净额相加等于 {@link Summary#receivedAmount()}：那个数是净额，不是正数收款。
     * 冲回单（{@code reversal_of} 非空）一律不进——它是把原单抵掉的凭证，不是又一笔钱。</p>
     */
    private Map<Long, List<PayLine>> payLinesByBill(long tid, List<FeeBill> bills) {
        Map<Long, List<PayLine>> m = new HashMap<>();
        List<Long> ids = bills.stream().map(FeeBill::getId).filter(Objects::nonNull)
                .distinct().collect(Collectors.toList());
        if (ids.isEmpty()) {
            return m;
        }
        String ph = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[ids.size() + 1];
        args[0] = tid;
        for (int i = 0; i < ids.size(); i++) {
            args[i + 1] = ids.get(i);
        }
        for (Map<String, Object> r : jdbc.queryForList(
                "select bill_id, operator_name, amount from payments where tenant_id = ? "
                        + "and status = 'RECORDED' and reversal_of is null and bill_id in (" + ph + ")", args)) {
            Object bid = r.get("bill_id");
            if (!(bid instanceof Number n)) {
                continue;
            }
            Object raw = r.get("amount");
            BigDecimal amt = raw == null ? BigDecimal.ZERO
                    : (raw instanceof BigDecimal bd ? bd : new BigDecimal(raw.toString()));
            Object op = r.get("operator_name");
            m.computeIfAbsent(n.longValue(), k -> new ArrayList<>())
                    .add(new PayLine(n.longValue(), op == null ? "" : op.toString(), amt));
        }
        return m;
    }

    /**
     * 瞬态回填（v7.5）：每张单的「累计已退」与「剩余多收」，只给读端用、不落库。
     *
     * <p>账单列表原来只给应收：界面要判断「这张单退过多少、还剩多少多收」得跳去退款台账
     * （`GET /bills/refunds`）再按账单号找。这里用两次 group by 把两个数直接填到实体的瞬态字段
     * （{@code @TableField(exist = false)}），JSON 形状不变、库表不变，`GET /elders/{id}/bills`
     * 与单张详情都能看到。</p>
     *
     * <p><b>「剩余多收」的算法必须和账龄、退款台账一字不差</b>：有效收款净额（{@code RECORDED 且
     * reversal_of 为空}，天然含负数退款）− 应收，小于 0 记 0。三处各写一遍迟早走岔，所以这里直接复用
     * {@link #receivedByBill} 的结果，不另算净额。</p>
     */
    private void fillRefundStats(List<FeeBill> bills) {
        if (bills == null || bills.isEmpty()) {
            return;
        }
        long tid = TenantContext.requireTenantId();
        Map<Long, BigDecimal> received = receivedByBill(tid, bills);
        Map<Long, BigDecimal> refunded = refundedByBill(tid, bills);
        for (FeeBill b : bills) {
            BigDecimal rec = received.getOrDefault(b.getId(), BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
            BigDecimal ref = refunded.getOrDefault(b.getId(), BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
            BigDecimal due = (b.getAmount() == null ? BigDecimal.ZERO : b.getAmount()).setScale(2, RoundingMode.HALF_UP);
            BigDecimal over = rec.subtract(due);
            b.setRefunded(ref);
            b.setOverpaid(over.compareTo(BigDecimal.ZERO) > 0 ? over : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
        }
    }

    /**
     * 这个账期每张单的「累计已退」（{@code status=RECORDED 且 reversal_of 为空 且 amount < 0} 的绝对值之和；
     * 没有退款的不在 map 里）。判据与 {@code PaymentService#refundLedger} 一致。
     */
    private Map<Long, BigDecimal> refundedByBill(long tid, List<FeeBill> bills) {
        Map<Long, BigDecimal> m = new HashMap<>();
        List<Long> ids = bills.stream().map(FeeBill::getId).filter(Objects::nonNull)
                .distinct().collect(Collectors.toList());
        if (ids.isEmpty()) {
            return m;
        }
        String ph = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[ids.size() + 1];
        args[0] = tid;
        for (int i = 0; i < ids.size(); i++) {
            args[i + 1] = ids.get(i);
        }
        for (Map<String, Object> r : jdbc.queryForList(
                "select bill_id, sum(-amount) as refunded from payments where tenant_id = ? "
                        + "and status = 'RECORDED' and reversal_of is null and amount < 0 "
                        + "and bill_id in (" + ph + ") group by bill_id", args)) {
            Object bid = r.get("bill_id");
            Object v = r.get("refunded");
            if (bid instanceof Number n) {
                m.put(n.longValue(), v == null ? BigDecimal.ZERO
                        : (v instanceof BigDecimal bd ? bd : new BigDecimal(v.toString())));
            }
        }
        return m;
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

    /** 一组聚合：老人去重数 + 账单张数 + 应收合计 + 已收合计 */
    private static final class Agg {
        private final Set<Long> elders = new HashSet<>();
        private int bills;
        private BigDecimal amount = BigDecimal.ZERO;
        private BigDecimal received = BigDecimal.ZERO;

        void add(Long elderId, BigDecimal amt, BigDecimal paid) {
            if (elderId != null) {
                elders.add(elderId);
            }
            bills++;
            amount = amount.add(amt);
            received = received.add(paid == null ? BigDecimal.ZERO : paid);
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

    /**
     * 该账期「当前有效的那张正单」：{@code correction_of} 为空（正单）、且没被冲正过（{@code CANCELLED}），取版本最大的一张。
     *
     * <p>v5.70 前这里写死 {@code version = 1}，冲正后原单变 CANCELLED 也照样被命中，
     * 于是「再点一次出账」返回的是一张已作废的账单——这是本次要修的那个缺陷。</p>
     */
    private FeeBill findOne(long elderId, String period) {
        LambdaQueryWrapper<FeeBill> w = new LambdaQueryWrapper<FeeBill>()
                .eq(FeeBill::getElderId, elderId)
                .eq(FeeBill::getPeriod, period)
                .isNull(FeeBill::getCorrectionOf)      // 正单：冲正单的 correction_of 指向原单
                .ne(FeeBill::getStatus, "CANCELLED")   // 已作废的不能再被幂等命中
                .orderByDesc(FeeBill::getVersion)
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

    /**
     * 账期规范化：空 → 当前月，其余只认 {@code YYYY-MM} 且月份真实。
     *
     * <p>汇总、汇总导出、收款流水都用这一条校验。三处各写一份「YYYY-MM 校验」，错法一定会分叉
     * （比如一处接受 {@code 2026-13}、另一处不接受，界面就不知道该信谁）。</p>
     */
    public String normalizePeriod(String raw) {
        YearMonth ym = (raw == null || raw.isBlank()) ? YearMonth.now() : parsePeriod(raw);
        return ym.toString();
    }

    /** 院区名批量查询的对外包装：收款流水等复用它，避免两套 jdbc 查同一张组织表 */
    public Map<Long, String> orgNamesFor(List<Long> orgIds) {
        return orgNames(TenantContext.requireTenantId(),
                orgIds.stream().filter(Objects::nonNull).collect(Collectors.toList()));
    }

    /**
     * 单张账单导出 CSV（v7.7）：抬头（长者／院区／账期／状态／应收／净收／累计已退／剩余多收／未收）→
     * 明细行（项目、单位、数量、单价、金额、说明）→ 合计核对 → 注与提示。
     *
     * <p>与 {@code GET /elders/{id}/bills/{billId}} 同一份计算：直接调 {@link #getOfElder}，不另算一套
     * （否则迟早出现「页面 3900、文件 3800」）。净收复用 {@code receivedByBill}；累计已退与剩余多收用 v7.5
     * 的两个瞬态字段（读端已回填）。</p>
     */
    public CsvSheet billCsv(long elderId, long billId) {
        FeeBill b = getOfElder(elderId, billId);
        ElderlyProfile p = requireElderInScope(elderId);
        long tid = TenantContext.requireTenantId();

        String orgName = "公共池（未指定院区）";
        if (p.getOrgId() != null) {
            String n = orgNamesFor(List.of(p.getOrgId())).get(p.getOrgId());
            orgName = n == null ? ("院区 #" + p.getOrgId()) : n;
        }
        BigDecimal due = scale(b.getAmount());
        BigDecimal received = scale(receivedByBill(tid, List.of(b)).getOrDefault(b.getId(), BigDecimal.ZERO));
        BigDecimal refunded = scale(b.getRefunded());
        BigDecimal overpaid = scale(b.getOverpaid());
        BigDecimal unpaid = due.subtract(received);
        if (unpaid.signum() < 0) {
            unpaid = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }

        List<BillItem> items = b.getItems() == null ? List.of() : b.getItems();
        BigDecimal itemSum = BigDecimal.ZERO;
        for (BillItem it : items) {
            itemSum = itemSum.add(scale(it.getAmount()));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("账单号,").append(csvCell(b.getBillNo())).append('\n');
        sb.append("长者,").append(csvCell(p.getName() + (p.getElderNo() == null ? "" : "（档案号 " + p.getElderNo() + "）"))).append('\n');
        sb.append("院区,").append(csvCell(orgName)).append('\n');
        sb.append("账期,").append(csvCell(b.getPeriod() + "（" + b.getPeriodStart() + " ~ " + b.getPeriodEnd() + "）")).append('\n');
        sb.append("护理等级,").append(csvCell(b.getCareLevel())).append('\n');
        sb.append("状态,").append(csvCell(billStatusCn(b.getStatus()))).append('\n');
        sb.append("开具时间,").append(csvCell(b.getIssuedAt() == null ? "未出账" : b.getIssuedAt().toString())).append('\n');
        sb.append("应收,").append(due.toPlainString()).append('\n');
        sb.append("净收,").append(received.toPlainString()).append('\n');
        sb.append("累计已退,").append(refunded.toPlainString()).append('\n');
        sb.append("剩余多收,").append(overpaid.toPlainString()).append('\n');
        sb.append("未收,").append(unpaid.toPlainString()).append('\n');
        sb.append("价目口径,").append(csvCell(b.getPriceRule())).append('\n');
        sb.append('\n');
        sb.append("项目,单位,数量,单价,金额,说明").append('\n');
        for (BillItem it : items) {
            sb.append(csvCell(it.getItemName())).append(',')
                    .append(csvCell(it.getUnit())).append(',')
                    .append(qty(it.getQuantity())).append(',')
                    .append(scale(it.getUnitPrice()).toPlainString()).append(',')
                    .append(scale(it.getAmount()).toPlainString()).append(',')
                    .append(csvCell(it.getRemark())).append('\n');
        }
        sb.append('\n');
        boolean same = itemSum.compareTo(due) == 0;
        sb.append("合计,").append("应收 ").append(due.toPlainString())
                .append(" / 明细之和 ").append(scale(itemSum).toPlainString())
                .append(same ? "（一致）" : "（不一致：这张单的明细没对上应收，别拿它当对账依据）").append('\n');
        sb.append('\n');
        sb.append("注,").append(csvCell("净收 = 有效收款净额（含退款，退完多收会归零）；"
                + "未收 = 应收 − 净收，小于 0 记 0；累计已退 = 这张单全部退款单合计；"
                + "剩余多收 = 净收 − 应收（小于 0 记 0）。金额两位小数、不加千分位。")).append('\n');
        sb.append("提示,").append(csvCell("账单是流水，不能改不能删：算错了走冲正（出负数红冲单），"
                + "收多了走退款（另记一条负数收款单）。这张文件与页面同一份计算，不含身份证与手机号。")).append('\n');

        return new CsvSheet(sb.toString(), items.size(), "bill-" + b.getBillNo() + ".csv");
    }

    /** 账单状态的中文（导出的抬头写给家属看，不能只留 ISSUED） */
    private static String billStatusCn(String st) {
        if (st == null) {
            return "—";
        }
        return switch (st) {
            case "DRAFT" -> "草稿（还没出账，不算应收）";
            case "ISSUED" -> "已出账";
            case "SETTLED" -> "已结清";
            case "CANCELLED" -> "已作废（已出负数冲正单）";
            default -> st;
        };
    }

    /** 明细数量：去掉尾零，2、1.5、0.5 这样写（1234.0000 → 1234） */
    private static String qty(BigDecimal q) {
        if (q == null) {
            return "";
        }
        return q.stripTrailingZeros().toPlainString();
    }
    /** CSV 单元格：逗号 / 双引号 / 换行才加引号，内部引号翻倍（与 ElderService 同一套） */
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

    /** CSV 一次导出：正文 + 数据行数（不含表头区与空行）+ 文件名（由账期推出，ASCII 安全） */
    public record CsvSheet(String text, int rows, String fileName) {
    }

    /** 生成结果：账单 + 这次是不是「早就出过、原样还给你」 */
    public record GenResult(FeeBill bill, boolean repeat) {
    }

    /** 冲正结果：新出的负数单 + 被冲正的原单（已带 CANCELLED 状态与 note，界面直接展示） */
    public record ReverseResult(FeeBill reversed, FeeBill original) {
    }

    /** 出账结果：账单 + 这次是不是「早就出过账、原样还给你」（v5.79） */
    public record IssueResult(FeeBill bill, boolean repeat) {
    }

    /** 应收账款账龄（v6.5，只读）：只算已出账（ISSUED）的账单，按「欠了多久」分桶 */
    public record AgingResult(String asOf, String basis, String countedStatus,
                              List<AgingBucket> buckets, List<AgingGroup> byOrg,
                              List<AgingOrgBucket> byOrgBucket, List<AgingGroup> byCareLevel,
                              Overpaid overpaid,
                              List<AgingOverpaidBill> overpaidBills,
                              List<AgingDue> dueSoon,
                              List<AgingOffender> worstOffenders, int offenderBills, AgingTotals totals,
                              String statusNote, String scopeNote, String hint) {
    }

    /**
     * 到期提醒的一行（v6.9）：一张「7 天内到期、还有未收余额」的单。
     *
     * <p>与 {@link AgingOffender} 分成两个 record，是因为差的那一个数语义相反：
     * 催收清单的 {@code daysPastDue} 已经欠了几天（> 0），这里的 {@code daysUntilDue} 还剩几天（1..7）。
     * 用一个字段加正负号表示两件事，读代码的人迟早读错。</p>
     *
     * <p>v7.1 起带 {@code orgId}/{@code orgName}：两份名单都是全租户一份，院长与片区主管拿到同一张表时要能按院区分开看。
     * 院区在同一轮扫描里已由 {@code orgOfElder} 知道，不另查库；公共池 {@code orgId} 如实为 null。</p>
     */
    public record AgingDue(long elderId, String elderName, Long orgId, String orgName,
                           String billNo, String period, String periodEnd,
                           BigDecimal outstanding, long daysUntilDue, String bucket) {
    }

    /** 一个账龄桶；{@code outstanding} = 桶内这些单的应收 − 已收（恒 > 0，已结清的不进桶） */
    public record AgingBucket(String code, String label, int bills, int elders,
                              BigDecimal amount, BigDecimal received, BigDecimal outstanding) {
    }

    /**
     * 院区 × 桶交叉的一行（v7.0）：一个院区的七桶，{@code cells} 固定按 {@link #AGING_BUCKETS} 顺序、七个一个不少
     * （0 张的桶也给 0，空桶不等于「没算」）。单元复用 {@link AgingBucket}，桶代码与全局七桶同一套。
     */
    public record AgingOrgBucket(String key, String name, List<AgingBucket> cells) {
    }

    /** 分组行：{@code byOrg} 用 orgId（公共池为 "pool"）作 key，{@code byCareLevel} 用护理档名作 key */
    public record AgingGroup(String key, String name, int bills, int elders,
                             BigDecimal amount, BigDecimal received, BigDecimal outstanding) {
    }

    /** 催收清单的一行：一张已过期、还有未收余额的账单 */
    public record AgingOffender(long elderId, String elderName, Long orgId, String orgName,
                                String billNo, String period, String periodEnd,
                                BigDecimal outstanding, long daysPastDue, String bucket) {
    }

    /**
     * 多收待退清单的一行（v7.2）：一张「已收 > 应收」的单，告诉你这笔多出来的钱该退给谁。
     *
     * <p>{@code amount} 是这张单的应收、{@code received} 是已收、{@code overpaid} = received − amount（恒 > 0）。
     * 多收不进账龄桶（那不是欠款，是待退的钱）；清单**不截断、不受 topN 影响**——退钱漏一个人就是漏一个人。
     * 与两份名单一样带 {@code orgId}/{@code orgName}（公共池 {@code orgId} 为 null），按院区能分开退。
     * 没有档案的单（{@code elderId} 为空）没法进清单，只计入 {@link Overpaid} 的张数与金额。</p>
     */
    public record AgingOverpaidBill(long elderId, String elderName, Long orgId, String orgName,
                                    String billNo, String period, String periodEnd,
                                    BigDecimal amount, BigDecimal received, BigDecimal overpaid) {
    }

    /** 多收待退：单张账单「已收 > 应收」的部分，不进账龄 */
    public record Overpaid(int bills, BigDecimal amount) {
    }

    /** 已出账账单的全量三个数（含已结清的单） */
    public record AgingTotals(int bills, BigDecimal amount, BigDecimal received, BigDecimal outstanding) {
    }

    /**
     * 月度账目汇总（v5.61，只读；v5.81 拆「已出账／已收」）。
     *
     * <p>{@code elderCount} 是「有账单的老人去重数」而不是档案总数：没出账的人不在这个月这张表里。
     * {@code amount}（应收）/ {@code receivedAmount}（已收）/ {@code outstandingAmount}（未收）三个数同源同范围；
     * {@code byOrg} 与 {@code byCareLevel} 的老人数、张数、{@code amount}、{@code received} 分别相加都等于顶层——
     * 因为一张账单只属一位老人、只有一个护理等级快照。</p>
     */
    public record Summary(String period, LocalDate periodStart, LocalDate periodEnd,
                          int elderCount, int billCount, BigDecimal amount,
                          BigDecimal receivedAmount, BigDecimal outstandingAmount,
                          int orphanBills, String statusNote, String scopeNote, String priceRule,
                          List<SummaryRow> byOrg, List<LevelRow> byCareLevel,
                          List<CollectorRow> byOperator, String operator,
                          Long orgId, String orgName, String hint) {
    }

    /**
     * 一个经手人的收款合计（v7.13，只读）：{@code operator} 为空 = 凭证上没记操作人（历史接口直调）。
     *
     * <p>三个数的关系：{@code amount} = 净额（正数收款 + 负数退款），{@code refunded} = 其中退出去的钱（正数表示退了这么多），
     * 所以「收款 = amount + refunded」。全部经手人的 {@code amount} 相加等于 {@link Summary#receivedAmount()}——
     * 那个数本来就是净额，不是正数收款；拿它当「收了多少」之前先把退款加回去。</p>
     */
    public record CollectorRow(String operator, int payments, BigDecimal amount, BigDecimal refunded) {
    }

    /** 一笔付款明细（v7.13）：只用于在内存里按院区/护理档/经手人归集，不对外暴露 */
    private record PayLine(Long billId, String operatorName, BigDecimal amount) {
    }

    /** 按经手人归集的中间态：笔数、净额、其中退款 */
    private static final class CollectorAgg {
        int payments;
        BigDecimal amount = BigDecimal.ZERO;
        BigDecimal refunded = BigDecimal.ZERO;
    }

    /**
     * 筛人用的哨兵（v7.14）：{@code __none__} ＝「只看没记操作人的凭证」，与真实姓名分开列出——
     * 万一真有人叫这个名字，那是他自己撞上了，总比把哨兵当通配符安全。
     */
    private static final String NONE_OPERATOR = "__none__";

    /** 空／纯空白等于不筛（同 v7.11／v7.12 的筛法）；其余 trim 后原样用 */
    private static String normalizeOperator(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    /** 回显用：{@code __none__} 说成人话，其余原样 */
    private static String displayOperator(String op) {
        return NONE_OPERATOR.equals(op) ? "未记录（接口直调）" : op;
    }

    /**
     * 只留下这个经手人名下的明细（v7.14）。没筛就原样返回（不复制一层）；筛了才建新 map。
     *
     * <p>一整张单都没有他的凭证就不进 map——后面 {@code paidOfBill} 取不到按 0 算：
     * 账还在（应收算它），钱不算他的。孤儿与范围外本来就不在这份明细里，筛人也不会把它们捞回来。</p>
     */
    private Map<Long, List<PayLine>> filterByOperator(Map<Long, List<PayLine>> all, String opFilter) {
        if (opFilter == null) {
            return all;
        }
        Map<Long, List<PayLine>> out = new HashMap<>();
        for (Map.Entry<Long, List<PayLine>> e : all.entrySet()) {
            List<PayLine> keep = new ArrayList<>();
            for (PayLine l : e.getValue()) {
                boolean hit = NONE_OPERATOR.equals(opFilter)
                        ? l.operatorName().isEmpty()
                        : opFilter.equals(l.operatorName());
                if (hit) {
                    keep.add(l);
                }
            }
            if (!keep.isEmpty()) {
                out.put(e.getKey(), keep);
            }
        }
        return out;
    }

    /** 一个院区的合计：{@code orgId} 为空 = 租户公共池 */
    public record SummaryRow(Long orgId, String orgName, int elders, int bills, BigDecimal amount,
                             BigDecimal received) {
    }

    /** 一个护理档的合计（护理档是出账时的快照，已按 FeeRule 归并） */
    public record LevelRow(String careLevel, int elders, int bills, BigDecimal amount,
                           BigDecimal received) {
    }
}
