package com.techhouse.finance.application;

import com.techhouse.finance.domain.Partner;
import com.techhouse.finance.web.dto.PartnerDtos;
import com.techhouse.shared.exception.BusinessException;
import com.techhouse.shared.exception.ResourceNotFoundException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Manages company owners, invoice investors, and the work partner's shared profile. */
@Service
@RequiredArgsConstructor
public class PartnerService {

    private final EntityManager em;
    private final JdbcTemplate jdbc;

    @Transactional(readOnly = true)
    public List<PartnerDtos.PartnerResponse> list(UUID storeId) {
        record Funded(BigDecimal usd, int invoices) {}
        Map<UUID, Funded> funded = new HashMap<>();
        jdbc.query("""
                select p.partner_id, sum(p.amount_usd), count(distinct p.invoice_id)
                from purchase_invoice_payments p join purchase_invoices i on i.id = p.invoice_id
                where i.store_id = ? and i.voided_at is null and p.partner_id is not null
                group by p.partner_id""",
                rs -> {
                    funded.put(rs.getObject(1, UUID.class), new Funded(rs.getBigDecimal(2), rs.getInt(3)));
                }, storeId);
        Map<UUID, UUID> advanceProfiles = new HashMap<>();
        jdbc.query("select partner_id, id from staff_people where store_id = ? and partner_id is not null",
                rs -> { advanceProfiles.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)); }, storeId);
        Map<UUID, BigDecimal> workBalances = new HashMap<>();
        jdbc.query("""
                select p.id, coalesce((select sum(a.share_usd) from work_partner_approvals a where a.partner_id = p.id), 0)
                    - coalesce((select sum(m.usd) from work_partner_payments m where m.partner_id = p.id), 0)
                from partners p where p.store_id = ? and p.kind = 'WORK'""",
                rs -> { workBalances.put(rs.getObject(1, UUID.class), rs.getBigDecimal(2)); }, storeId);
        return em.createQuery("select p from Partner p where p.storeId = :store order by p.kind desc, p.name", Partner.class)
                .setParameter("store", storeId).getResultList().stream()
                .map(p -> {
                    Funded f = funded.getOrDefault(p.getId(), new Funded(BigDecimal.ZERO, 0));
                    return new PartnerDtos.PartnerResponse(p.getId(), p.getName(), p.getKind(),
                            p.getProfitPercent().stripTrailingZeros(), p.getPhone(), p.getNotes(), p.isActive(),
                            f.usd().setScale(2, RoundingMode.HALF_UP), f.invoices(), p.getVersion(), advanceProfiles.get(p.getId()), workBalances.get(p.getId()));
                })
                .toList();
    }

    @Transactional(readOnly = true)
    public PartnerDtos.PartnerResponse get(UUID storeId, UUID id) {
        return list(storeId).stream().filter(p -> p.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("PARTNER_NOT_FOUND", "Partner", id));
    }

    @Transactional
    public PartnerDtos.PartnerResponse create(UUID storeId, PartnerDtos.PartnerRequest r) {
        if (r.kind() == null) {
            throw BusinessException.onField(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "kind", "Choose a partner type");
        }
        LocalDate start = null;
        if (Partner.WORK.equals(r.kind())) {
            jdbc.queryForObject("select id from stores where id = ? for update", UUID.class, storeId);
            if (Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from partners where store_id = ? and kind = 'WORK')",
                    Boolean.class, storeId))) {
                throw BusinessException.onField(HttpStatus.CONFLICT, "WORK_PARTNER_EXISTS", "kind", "A work partner already exists");
            }
            LocalDate today = LocalDate.now(zone(storeId));
            start = r.startDate() == null ? today : r.startDate();
            if (start.isAfter(today) || start.isBefore(today.minusYears(10))) {
                throw BusinessException.onField(HttpStatus.BAD_REQUEST, "INVALID_WORK_PERIOD", "startDate", "Choose a valid start date");
            }
        }
        String name = r.name().trim();
        requireUniqueName(storeId, name, null);
        Partner p = new Partner();
        p.setStoreId(storeId);
        p.setKind(r.kind());
        apply(p, r, name);
        em.persist(p);
        em.flush();
        if (start != null) saveRate(p, start);
        int linked;
        if (start != null && r.advanceProfileId() != null) {
            linked = jdbc.update("""
                    update staff_people set partner_id = ?
                    where id = ? and store_id = ? and partner_id is null
                    """, p.getId(), r.advanceProfileId(), storeId);
            if (linked == 0) {
                throw BusinessException.onField(HttpStatus.CONFLICT, "WORK_PROFILE_UNAVAILABLE", "advanceProfileId",
                        "Advance profile is already linked or unavailable");
            }
        } else {
            linked = jdbc.update("""
                update staff_people set partner_id = ?
                where store_id = ? and partner_id is null and lower(name) = lower(?)
                  and nullif(regexp_replace(phone, '[^0-9]', '', 'g'), '') =
                      nullif(regexp_replace(cast(? as text), '[^0-9]', '', 'g'), '')""",
                p.getId(), storeId, name, p.getPhone());
        }
        if (linked == 0) jdbc.update("insert into staff_people (id, store_id, partner_id) values (?, ?, ?)", p.getId(), storeId, p.getId());
        return get(storeId, p.getId());
    }

    @Transactional
    public PartnerDtos.PartnerResponse update(UUID storeId, UUID id, PartnerDtos.PartnerRequest r) {
        Partner p = require(storeId, id, true);
        if (r.version() == null || !r.version().equals(p.getVersion())) {
            throw new BusinessException(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION", "The record was modified by someone else");
        }
        String name = r.name().trim();
        requireUniqueName(storeId, name, id);
        BigDecimal previousRate = p.getProfitPercent();
        apply(p, r, name);
        em.flush();
        if (Partner.WORK.equals(p.getKind()) && previousRate.compareTo(p.getProfitPercent()) != 0) {
            saveRate(p, LocalDate.now(zone(storeId)));
        }
        return get(storeId, id);
    }

    /**
     * The partner paying an invoice part: must exist, be active and be of the kind the payment source says
     * (an OWNER payment from an owner, an INVESTOR payment from an investor).
     */
    @Transactional(readOnly = true)
    public Partner requirePayer(UUID storeId, UUID id, String kind, String field) {
        if (id == null) {
            throw BusinessException.onField(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", field, "Choose who paid");
        }
        Partner p = em.find(Partner.class, id);
        if (p == null || !p.getStoreId().equals(storeId)) {
            throw BusinessException.onField(HttpStatus.NOT_FOUND, "PARTNER_NOT_FOUND", field, "Partner not found");
        }
        if (!p.getKind().equals(kind)) {
            throw BusinessException.onField(HttpStatus.CONFLICT, "PARTNER_KIND_MISMATCH", field,
                    "This person is not an " + kind.toLowerCase());
        }
        if (!p.isActive()) {
            throw BusinessException.onField(HttpStatus.CONFLICT, "PARTNER_INACTIVE", field, "This person is inactive");
        }
        return p;
    }

    Partner require(UUID storeId, UUID id, boolean lock) {
        Partner p = lock ? em.find(Partner.class, id, LockModeType.PESSIMISTIC_WRITE) : em.find(Partner.class, id);
        if (p == null || !p.getStoreId().equals(storeId)) throw new ResourceNotFoundException("PARTNER_NOT_FOUND", "Partner", id);
        return p;
    }

    ZoneId zone(UUID storeId) {
        return ZoneId.of(jdbc.queryForObject("select timezone from stores where id = ?", String.class, storeId));
    }

    private void saveRate(Partner partner, LocalDate date) {
        jdbc.update("""
                insert into work_partner_rates (partner_id, effective_on, percent) values (?, ?, ?)
                on conflict (partner_id, effective_on) do update set percent = excluded.percent""",
                partner.getId(), date, partner.getProfitPercent());
    }

    private void requireUniqueName(UUID storeId, String name, UUID exceptId) {
        Long n = jdbc.queryForObject("select count(*) from partners where store_id = ? and lower(name) = lower(?) and id <> ?",
                Long.class, storeId, name, exceptId == null ? new UUID(0, 0) : exceptId);
        if (n != null && n > 0) {
            throw BusinessException.onField(HttpStatus.CONFLICT, "PARTNER_NAME_EXISTS", "name", "A partner with this name exists");
        }
    }

    private static void apply(Partner p, PartnerDtos.PartnerRequest r, String name) {
        p.setName(name);
        p.setProfitPercent(r.profitPercent().setScale(2, RoundingMode.HALF_UP));
        p.setPhone(blankToNull(r.phone()));
        p.setNotes(blankToNull(r.notes()));
        if (!Partner.WORK.equals(p.getKind()) && r.active() != null) p.setActive(r.active());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
