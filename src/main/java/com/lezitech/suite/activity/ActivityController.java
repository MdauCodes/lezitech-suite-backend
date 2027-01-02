package com.lezitech.suite.activity;

import com.lezitech.suite.common.Db;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** The activity log for owners and managers: filter by person, kind or "concerning only", with totals per person. */
@RestController
@Transactional(readOnly = true)
public class ActivityController {

    private static final ZoneId NAIROBI = ZoneId.of("Africa/Nairobi");
    private final Db db;

    public ActivityController(Db db) {
        this.db = db;
    }

    @GetMapping("/api/activity")
    public Map<String, Object> list(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
                                    @RequestParam(required = false) UUID userId, @RequestParam(required = false) String kind,
                                    @RequestParam(required = false) String receipt, @RequestParam(defaultValue = "false") boolean concerning) {
        LocalDate f = from == null ? LocalDate.now(NAIROBI).minusDays(6) : from;
        LocalDate t = to == null ? LocalDate.now(NAIROBI) : to;
        Object[] p = {"from", Timestamp.from(f.atStartOfDay(NAIROBI).toInstant()), "to", Timestamp.from(t.plusDays(1).atStartOfDay(NAIROBI).toInstant()),
                "user", userId, "kind", kind == null || kind.isBlank() ? null : kind.toUpperCase(), "concerning", concerning, "receipt", receipt == null || receipt.isBlank() ? null : receipt.trim().toUpperCase(java.util.Locale.ROOT)};
        String where = """
                created_at >= :from AND created_at < :to
                  AND (cast(:user as uuid) IS NULL OR user_id = cast(:user as uuid))
                  AND (cast(:kind as text) IS NULL OR kind = cast(:kind as text))
                  AND (cast(:receipt as text) IS NULL OR upper(detail->>'receipt') = :receipt
                      OR (kind='MPESA_MANUAL' AND EXISTS (SELECT 1 FROM payments p WHERE p.order_id=activity_events.order_id
                        AND p.tenant_id=activity_events.tenant_id AND p.method='MPESA' AND upper(p.reference)=:receipt
                        AND p.created_at=activity_events.created_at AND p.amount=activity_events.amount)))
                  AND (NOT :concerning OR severity = 'CONCERN')""";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", f.toString());
        out.put("to", t.toString());
        out.put("entries", db.list(EVENTS + "SELECT * FROM activity_events WHERE " + where + " ORDER BY created_at DESC LIMIT 500", p));
        out.put("byPerson", db.list(EVENTS + """
                SELECT user_id, coalesce(user_name, 'Someone') AS name, count(*) AS events,
                       count(*) FILTER (WHERE severity = 'CONCERN') AS concerns,
                       coalesce(sum(amount) FILTER (WHERE kind IN ('PRICE_CHANGE', 'BELOW_LOWEST_PRICE', 'DISCOUNT')), 0) AS given_up,
                       coalesce(sum(amount) FILTER (WHERE kind = 'REFUND'), 0) AS refunded,
                       coalesce(sum(amount) FILTER (WHERE kind = 'CASH_SHORT'), 0) AS cash_short
                FROM activity_events WHERE """ + " " + where + " GROUP BY user_id, user_name ORDER BY concerns DESC, given_up DESC", p));
        out.put("totals", db.one("Totals", EVENTS + """
                SELECT count(*) AS events, count(*) FILTER (WHERE severity = 'CONCERN') AS concerns,
                       coalesce(sum(amount) FILTER (WHERE kind IN ('PRICE_CHANGE', 'BELOW_LOWEST_PRICE', 'DISCOUNT')), 0) AS given_up
                FROM activity_events WHERE """ + " " + where, p));
        return out;
    }

    // Preserve the append-only log. Reclassify legacy system rows only with a matching
    // payment from the same transaction and a paid request for that tenant and order.
    private static final String EVENTS = """
            WITH classified AS (
                SELECT a.*, CASE WHEN a.kind = 'MPESA_MANUAL' AND a.user_name = 'system'
                     AND a.approved_by = 'system' AND a.detail->>'source' IS NULL THEN (
                    SELECT p.reference FROM payments p
                    JOIN mpesa_requests r ON r.tenant_id = p.tenant_id AND r.order_id = p.order_id
                        AND r.status = 'PAID' AND r.purpose = 'ORDER' AND r.receipt = p.reference
                    WHERE p.tenant_id = a.tenant_id AND p.order_id = a.order_id AND p.method = 'MPESA'
                      AND p.amount = a.amount AND p.created_at = a.created_at AND p.reference <> ''
                    LIMIT 1) END AS verified_receipt
                FROM activity_log a WHERE a.created_at >= :from AND a.created_at < :to
            ), activity_events AS (
                SELECT id, tenant_id, user_id, user_name, order_id, item_id, amount, created_at,
                    CASE WHEN verified_receipt IS NULL THEN approved_by END AS approved_by,
                    CASE WHEN verified_receipt IS NULL THEN kind ELSE 'MPESA_AUTO' END AS kind,
                    CASE WHEN verified_receipt IS NULL THEN severity ELSE 'INFO' END AS severity,
                    CASE WHEN verified_receipt IS NULL THEN summary ELSE
                        'M-Pesa automatically confirmed KES ' || amount || '. Receipt ' || verified_receipt END AS summary,
                    CASE WHEN verified_receipt IS NULL THEN detail ELSE
                        jsonb_build_object('source','PROMPT','receipt',verified_receipt) END AS detail
                FROM classified
                UNION ALL
                -- One event per settled request, also for deposits paid before this release.
                SELECT r.id, a.tenant_id, NULL::uuid, 'Online booking', a.order_id, a.item_id, r.amount,
                       r.updated_at, NULL::text, 'MPESA_AUTO', 'INFO',
                       'Booking deposit of KES ' || r.amount || ' automatically confirmed. Receipt ' || r.receipt
                         || CASE WHEN a.deposit_status='APPLIED' THEN ' · Applied to bill #' || coalesce(o.number::text, '?')
                                 WHEN a.status='CANCELLED' THEN ' · Cancelled booking, review payment' ELSE '' END,
                       jsonb_build_object('source','BOOKING_DEPOSIT','receipt',r.receipt,'receiptKey',a.receipt_key)
                FROM mpesa_requests r JOIN appointments a ON a.tenant_id=r.tenant_id AND a.id=r.appointment_id
                LEFT JOIN orders o ON o.id=a.order_id AND o.tenant_id=a.tenant_id
                WHERE r.tenant_id=:t AND r.purpose='APPOINTMENT' AND r.status='PAID' AND r.receipt=a.deposit_receipt
                  AND r.updated_at >= :from AND r.updated_at < :to
            )
            """;
}
