package com.techhouse.finance.application;

import com.techhouse.finance.domain.Partner;
import com.techhouse.identity.config.CurrentUser;
import com.techhouse.reporting.application.DashboardService;
import com.techhouse.shared.exception.BusinessException;
import com.techhouse.shared.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.HexFormat;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WorkPartnerService {
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private final JdbcTemplate jdbc;
    private final PartnerService partners;
    private final InvestorSettlementService investors;
    private final DashboardService dashboard;
    private final CashAccountService accounts;
    private final AdvanceService advances;
    private final ExchangeRateService rates;
    private final LedgerService ledger;

    private record Rate(LocalDate date, BigDecimal percent) {}
    private record Result(BigDecimal net, BigDecimal investor) {
        BigDecimal shop() { return net.subtract(investor); }
    }

    public record Batch(LocalDate from, LocalDate through, BigDecimal percent, BigDecimal netUsd,
                        BigDecimal investorUsd, BigDecimal adjustmentUsd, BigDecimal lossInUsd,
                        BigDecimal lossOutUsd, BigDecimal shareUsd) {}
    public record Approval(UUID id, Instant createdAt, Batch batch) {}
    public record Payment(UUID id, String kind, LocalDate date, BigDecimal amount, String currency, BigDecimal usd,
                          String account, String note, Instant createdAt) {}
    public record Preview(List<Batch> batches, BigDecimal shareUsd, BigDecimal lossUsd, String token) {}
    public record Statement(LocalDate from, LocalDate today, LocalDate latestThrough, BigDecimal availableUsd, BigDecimal carriedLossUsd,
                            BigDecimal owedUsd, BigDecimal owedSyp, Preview estimate,
                            List<Approval> approvals, List<Payment> payments) {}
    private record Context(Partner partner, ZoneId zone, List<Rate> rates, List<Approval> approvals) {
        LocalDate from() {
            return approvals.isEmpty() ? rates.getFirst().date() : approvals.getFirst().batch().through().plusDays(1);
        }

        BigDecimal loss() {
            return approvals.isEmpty() ? ZERO : approvals.getFirst().batch().lossOutUsd();
        }

        LocalDate today() { return LocalDate.now(zone); }
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Statement statement(UUID storeId, UUID id) {
        Context c = context(storeId, id, false);
        LocalDate lastDay = c.today().minusDays(1);
        Preview estimate = c.from().isAfter(lastDay) ? null : calculate(c, lastDay);
        UUID profile = profile(c.partner());
        var person = advances.person(storeId, profile);
        return new Statement(c.from(), c.today(), lastDay, available(id), c.loss(), person.owedUsd(), person.owedSyp(), estimate,
                c.approvals(), payments(id));
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Preview preview(UUID storeId, UUID id, LocalDate through) {
        Context c = context(storeId, id, false);
        validatePeriod(c, through);
        return calculate(c, through);
    }

    @Transactional
    public void approve(UUID storeId, UUID id, LocalDate through, String expected) {
        Context c = context(storeId, id, true);
        validatePeriod(c, through);
        Preview preview = calculate(c, through);
        if (!preview.token().equals(expected)) {
            throw new BusinessException(HttpStatus.CONFLICT, "WORK_PREVIEW_CHANGED", "Profit changed; review the new preview");
        }
        for (Batch b : preview.batches()) {
            jdbc.update("""
                    insert into work_partner_approvals
                        (partner_id, from_date, through_date, percent, net_usd, investor_usd, adjustment_usd,
                         loss_in_usd, loss_out_usd, share_usd, created_by)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    id, b.from(), b.through(), b.percent(), b.netUsd(), b.investorUsd(), b.adjustmentUsd(),
                    b.lossInUsd(), b.lossOutUsd(), b.shareUsd(), CurrentUser.idOrNull());
        }
    }

    @Transactional
    public void pay(UUID storeId, UUID id, UUID requestId, boolean offset, LocalDate date,
                    BigDecimal amount, String currency, UUID accountId, String note) {
        Partner partner = requireWork(storeId, id, true);
        String kind = offset ? "ADVANCE_OFFSET" : "WITHDRAWAL";
        List<Boolean> duplicate = jdbc.query("""
                select paid_on = ? and amount = ? and currency = ? and account_id is not distinct from cast(? as uuid)
                       and note is not distinct from cast(? as varchar)
                from work_partner_payments where id = ? and partner_id = ? and kind = ?
                """, (rs, row) -> rs.getBoolean(1), date, amount, currency, offset ? null : accountId, note, requestId, id, kind);
        if (!duplicate.isEmpty()) {
            if (duplicate.getFirst()) return;
            throw new BusinessException(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION", "Payment reference already in use");
        }
        if (date.isAfter(LocalDate.now(partners.zone(storeId)))) {
            throw BusinessException.onField(HttpStatus.BAD_REQUEST, "INVALID_WORK_PERIOD", "date", "Choose today or an earlier date");
        }
        ExchangeRateService.SaleRate rate = "USD".equals(currency) ? null : rates.saleRate(storeId)
                .orElseThrow(() -> new BusinessException(HttpStatus.CONFLICT, "EXCHANGE_RATE_REQUIRED", "No approved exchange rate"));
        BigDecimal usd = rate == null ? amount : amount.divide(rate.sellRate(), 4, RoundingMode.HALF_UP);
        if (usd.signum() <= 0 || usd.compareTo(available(id)) > 0) {
            throw BusinessException.onField(HttpStatus.CONFLICT, "WORK_BALANCE_INSUFFICIENT", "amount",
                    "Amount must be positive and within the approved balance");
        }
        if (!offset && accountId == null) {
            throw BusinessException.onField(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "accountId", "Choose a cash account");
        }
        UUID box = offset ? null : accounts.resolve(storeId, accountId, "accountId").getId();
        int inserted = jdbc.update("""
                insert into work_partner_payments (id, partner_id, kind, paid_on, amount, currency, rate, usd, account_id, note, created_by)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict (id) do nothing""",
                requestId, id, kind, date, amount, currency, rate == null ? null : rate.sellRate(), usd, box, note, CurrentUser.idOrNull());
        if (inserted == 0) {
            throw new BusinessException(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION", "Payment reference already in use");
        }
        if (offset) {
            advances.offsetFromProfit(storeId, profile(partner), currency, amount, note);
        } else {
            var entry = LedgerService.Entry.of(storeId, box, currency, "WORK_PROFIT_PAYOUT", amount.negate())
                    .ref("WORK_PARTNER", id).group(requestId).note(note);
            ledger.record(rate == null ? entry : entry.rate(rate.id(), rate.sellRate()));
        }
    }

    private Preview calculate(Context c, LocalDate through) {
        UUID storeId = c.partner().getStoreId();
        LocalDate from = c.from();
        BigDecimal adjustment = ZERO;
        if (!c.approvals().isEmpty()) {
            BigDecimal recognized = c.approvals().stream().map(Approval::batch)
                    .map(b -> b.netUsd().subtract(b.investorUsd()).add(b.adjustmentUsd())).reduce(ZERO, BigDecimal::add);
            adjustment = result(storeId, c.zone(), c.rates().getFirst().date(), from.minusDays(1)).shop().subtract(recognized);
        }
        BigDecimal loss = c.loss();
        BigDecimal share = ZERO;
        List<Batch> batches = new ArrayList<>();
        for (int i = 0; i < c.rates().size(); i++) {
            Rate rate = c.rates().get(i);
            LocalDate start = rate.date().isAfter(from) ? rate.date() : from;
            LocalDate end = through;
            if (i + 1 < c.rates().size() && !c.rates().get(i + 1).date().isAfter(through)) {
                end = c.rates().get(i + 1).date().minusDays(1);
            }
            if (end.isBefore(start)) continue;
            Result result = result(storeId, c.zone(), start, end);
            BigDecimal distributable = result.shop().add(adjustment).subtract(loss);
            BigDecimal earned = distributable.max(ZERO).multiply(rate.percent()).movePointLeft(2).setScale(4, RoundingMode.HALF_UP);
            BigDecimal remainingLoss = distributable.negate().max(ZERO);
            batches.add(new Batch(start, end, rate.percent(), result.net(), result.investor(), adjustment, loss, remainingLoss, earned));
            adjustment = ZERO;
            loss = remainingLoss;
            share = share.add(earned);
        }
        return new Preview(batches, share, loss, token(batches));
    }

    private Result result(UUID store, ZoneId zone, LocalDate from, LocalDate to) {
        return new Result(dashboard.profitAndLoss(store, zone, from, to).netProfitUsd(),
                investors.profitBetween(store, zone, from, to));
    }

    private Context context(UUID store, UUID id, boolean lock) {
        Partner partner = requireWork(store, id, lock);
        List<Rate> history = jdbc.query("""
                select effective_on, percent from work_partner_rates where partner_id = ? order by effective_on""",
                (rs, row) -> new Rate(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2)), id);
        return new Context(partner, partners.zone(store), history, approvals(id));
    }

    private Partner requireWork(UUID store, UUID id, boolean lock) {
        Partner p = partners.require(store, id, lock);
        if (!Partner.WORK.equals(p.getKind())) throw new ResourceNotFoundException("PARTNER_NOT_FOUND", "Work partner", id);
        return p;
    }

    private static void validatePeriod(Context c, LocalDate through) {
        if (through.isBefore(c.from()) || !through.isBefore(c.today())) {
            throw BusinessException.onField(HttpStatus.BAD_REQUEST, "INVALID_WORK_PERIOD", "through",
                    "Choose a completed day in the open period");
        }
    }

    private UUID profile(Partner p) {
        return jdbc.queryForObject("select id from staff_people where store_id = ? and partner_id = ?",
                UUID.class, p.getStoreId(), p.getId());
    }

    private BigDecimal available(UUID id) {
        return jdbc.queryForObject("""
                select coalesce((select sum(share_usd) from work_partner_approvals where partner_id = ?), 0)
                    - coalesce((select sum(usd) from work_partner_payments where partner_id = ?), 0)
                """, BigDecimal.class, id, id);
    }

    private List<Approval> approvals(UUID id) {
        return jdbc.query("""
                select id, created_at, from_date, through_date, percent, net_usd, investor_usd, adjustment_usd,
                       loss_in_usd, loss_out_usd, share_usd
                from work_partner_approvals where partner_id = ? order by through_date desc
                """, (rs, row) -> new Approval(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(),
                new Batch(rs.getObject(3, LocalDate.class), rs.getObject(4, LocalDate.class), rs.getBigDecimal(5),
                        rs.getBigDecimal(6), rs.getBigDecimal(7), rs.getBigDecimal(8), rs.getBigDecimal(9),
                        rs.getBigDecimal(10), rs.getBigDecimal(11))), id);
    }

    private List<Payment> payments(UUID id) {
        return jdbc.query("""
                select p.id, p.kind, p.paid_on, p.amount, p.currency, p.usd, a.name, p.note, p.created_at
                from work_partner_payments p left join cash_accounts a on a.id = p.account_id
                where p.partner_id = ? order by p.created_at desc, p.id
                """, (rs, row) -> new Payment(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, LocalDate.class),
                rs.getBigDecimal(4), rs.getString(5), rs.getBigDecimal(6), rs.getString(7), rs.getString(8),
                rs.getTimestamp(9).toInstant()), id);
    }

    private static String token(List<Batch> batches) {
        String content = batches.stream().map(WorkPartnerService::normalized).toList().toString();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Batch normalized(Batch b) {
        return new Batch(b.from(), b.through(), b.percent().stripTrailingZeros(), b.netUsd().stripTrailingZeros(),
                b.investorUsd().stripTrailingZeros(), b.adjustmentUsd().stripTrailingZeros(), b.lossInUsd().stripTrailingZeros(),
                b.lossOutUsd().stripTrailingZeros(), b.shareUsd().stripTrailingZeros());
    }
}
