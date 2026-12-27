package com.lezitech.suite.sales;

import com.lezitech.suite.activity.ActivityLog;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Body;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.tenant.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "Customer gave" and "Give back", for every place staff take money. The server works out what goes back; a page sends
 * the figure it showed ({@code giveBackShown}) and is refused if the two differ. Extra cash is change: it went in and out,
 * so no figure moves. Extra by M-Pesa (a typed code) is given back in cash from the drawer, so the till counts it on both
 * sides. Card and bank take the exact amount.
 */
@Component
public class CashGiven {

    /** A cashier needs a manager's PIN when more than this goes back in cash on one sale for an M-Pesa payment. */
    static final BigDecimal PIN_ABOVE = new BigDecimal("1000");

    /** One way of paying: {@code amount} is the share that counts; {@code given} and {@code back} are what was handled. */
    public record Line(String method, BigDecimal amount, BigDecimal given, BigDecimal back, String reference) {
    }

    private final Db db;
    private final ApprovalService approvals;
    private final ActivityLog activity;

    public CashGiven(Db db, ApprovalService approvals, ActivityLog activity) {
        this.db = db;
        this.approvals = approvals;
        this.activity = activity;
    }

    /**
     * Split what was handed over into the share of {@code due} and what goes back: from cash first, then from M-Pesa.
     * An M-Pesa excess is only accepted from a page that says what it showed to give back, so an automatic M-Pesa
     * result (or an older page) is refused as before.
     */
    public List<Line> split(List<Map<String, Object>> payments, BigDecimal due, boolean mayGiveBackMpesa) {
        List<Body> rows = payments.stream().map(Body::new).filter(p -> p.num("amount", BigDecimal.ZERO).signum() > 0).toList();
        BigDecimal cash = total(rows, "CASH");
        BigDecimal mpesa = total(rows, "MPESA");
        BigDecimal sum = rows.stream().map(p -> p.num("amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal over = sum.subtract(due.max(BigDecimal.ZERO)).max(BigDecimal.ZERO);
        BigDecimal fromCash = over.min(cash);
        BigDecimal fromMpesa = over.subtract(fromCash);
        // With nothing on the bill there is nothing an M-Pesa payment could be more than.
        if (fromMpesa.signum() > 0 && (!mayGiveBackMpesa || due.signum() <= 0 || fromMpesa.compareTo(mpesa) > 0)) {
            BigDecimal other = sum.subtract(cash);
            if (other.compareTo(mpesa) > 0) {
                throw ApiException.bad("A card, bank or account payment must be the exact amount. " + plain(due) + " is left to pay");
            }
            throw ApiException.bad("That is more than the " + due.toPlainString() + " still to pay. Only cash can give change, so lower the card, M-Pesa or account amount");
        }
        List<Line> out = new ArrayList<>();
        for (Body p : rows) {
            String method = p.str("method").toUpperCase();
            BigDecimal handed = p.num("amount");
            BigDecimal amount = handed;
            if ("CASH".equals(method)) {
                BigDecimal back = fromCash.min(amount);
                fromCash = fromCash.subtract(back);
                out.add(new Line(method, amount.subtract(back), handed, back, p.str("reference", null)));
            } else if ("MPESA".equals(method) && fromMpesa.signum() > 0) {
                BigDecimal back = fromMpesa.min(amount);
                fromMpesa = fromMpesa.subtract(back);
                out.add(new Line(method, amount.subtract(back), handed, back, p.str("reference", null)));
            } else {
                out.add(new Line(method, amount, null, null, p.str("reference", null)));
            }
        }
        return out;
    }

    private static BigDecimal total(List<Body> rows, String method) {
        return rows.stream().filter(p -> method.equalsIgnoreCase(p.str("method"))).map(p -> p.num("amount"))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** A cash deposit taken with the sale was part of the same money handed over: one "Customer gave" for both. */
    public List<Line> withDeposit(List<Line> lines, BigDecimal deposit) {
        if (deposit.signum() <= 0) {
            return lines;
        }
        List<Line> out = new ArrayList<>(lines);
        for (int i = out.size() - 1; i >= 0; i--) {
            Line l = out.get(i);
            if ("CASH".equals(l.method())) {
                out.set(i, new Line("CASH", l.amount(), l.given().add(deposit), l.back(), l.reference()));
                return out;
            }
        }
        return out;
    }

    /**
     * Account, rent, rounds and the door: {@code amount} is what is being paid and {@code given} what was handed over.
     * A page that sends no {@code given} is an older one: what it says was paid is what was paid.
     */
    public Line handover(String method, BigDecimal amount, Body request) {
        String m = method.toUpperCase();
        BigDecimal given = request.num("given", null);
        if (given == null) {
            return new Line(m, amount, null, null, request.str("reference", null));
        }
        if (given.compareTo(amount) < 0) {
            throw ApiException.bad("What the customer gave is less than the " + plain(amount) + " being paid");
        }
        BigDecimal back = given.subtract(amount);
        if (back.signum() > 0 && !"CASH".equals(m) && !"MPESA".equals(m)) {
            throw ApiException.bad("A card, bank or cheque payment must be the exact amount. No cash is given back");
        }
        return new Line(m, amount, given, back, request.str("reference", null));
    }

    /**
     * One M-Pesa code, one writer at a time, until the transaction ends. Taken by everything that writes a code, exact
     * payments too, so the check on extra money below never misses a payment being saved at the same moment. Exact
     * payments are never refused here: one message may be split over two bills. Sorted, so two never wait on each other.
     * Order of locks: the order or lease, then the codes, then the customer's day total, then the customer's row.
     */
    public void lockCodes(Collection<String> codes) {
        codes.stream().filter(c -> c != null).map(c -> c.trim().toUpperCase()).filter(c -> c.length() >= 6).distinct().sorted()
                .forEach(c -> db.list("SELECT pg_advisory_xact_lock(hashtext(:k))", "k", TenantContext.tenantId() + ":mpesa:" + c));
    }

    /** All the codes one payment on an order will write: its own, and those typed for the deposits waiting on its lines. */
    public void lockCodes(UUID orderId, List<Map<String, Object>> payments) {
        List<String> codes = new ArrayList<>();
        for (Map<String, Object> p : payments) {
            if ("MPESA".equalsIgnoreCase(String.valueOf(p.get("method"))) && p.get("reference") != null) {
                codes.add(String.valueOf(p.get("reference")));
            }
        }
        db.list("""
                SELECT empties_deposit_ref AS code FROM order_lines
                WHERE order_id = :o AND empties_deposit_method = 'MPESA' AND empties_deposit_ref IS NOT NULL""", "o", orderId)
                .forEach(r -> codes.add(String.valueOf(r.get("code"))));
        lockCodes(codes);
    }

    /**
     * The checks before anything is written: the page's figure, and for an M-Pesa excess the open till, the manager's
     * PIN and a code nobody has used. {@code till}: the caller's open till must exist (not at the customer's door).
     * Returns the name of the manager who approved with a PIN, or null when none was needed.
     */
    public String check(List<Line> lines, Body request, UUID orderId, boolean till) {
        return check(lines, request, orderId, till, orderId == null ? null
                : db.value("SELECT customer_id FROM orders WHERE id = :o", UUID.class, "o", orderId));
    }

    /** As above, naming the customer when the money is not on a sale (their account, their rent). */
    public String check(List<Line> lines, Body request, UUID orderId, boolean till, UUID customerId) {
        BigDecimal back = sum(lines.stream().map(Line::back).toList());
        boolean offline = request.has("offlineAt");
        if (request.has("giveBackShown")) {
            BigDecimal shown = request.num("giveBackShown");
            // A shilling's grace: the page rounds weighed goods its own way. The server's figure is the one stored.
            if (shown.subtract(back).abs().compareTo(BigDecimal.ONE) >= 0) {
                String said = "The amount to give back is KES " + grouped(back) + ", not KES " + grouped(shown);
                if (!offline) {
                    throw ApiException.conflict(said + ". Check it and take payment again");
                }
                activity.record("GIVE_BACK_DIFFERS", ActivityLog.CONCERN, "A sale made without internet showed a different figure. "
                        + said, orderId, null, back, null, Map.of());
            }
        }
        List<Line> extra = lines.stream().filter(l -> "MPESA".equals(l.method()) && l.back() != null && l.back().signum() > 0).toList();
        if (extra.isEmpty()) {
            return null;
        }
        if (!request.has("giveBackShown")) {
            throw ApiException.bad("That is more than is left to pay");
        }
        if (till && !offline && openShift() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "TILL_CLOSED",
                    "Start your till first: the money to give back comes out of your drawer.");
        }
        // Every M-Pesa amount in this payment needs its own code: any one of them can be what makes it "extra".
        List<String> codes = lines.stream().filter(l -> "MPESA".equals(l.method()))
                .map(l -> l.reference() == null ? "" : l.reference().trim().toUpperCase()).sorted().toList();
        // Two tills typing one code at the same moment: the second waits here, then finds the first one's row.
        lockCodes(codes);
        for (int i = 0; i < codes.size(); i++) {
            String code = codes.get(i);
            if (code.length() < 6) {
                throw ApiException.bad("Type the M-Pesa code from the customer's message before any money is given back");
            }
            if (i > 0 && code.equals(codes.get(i - 1))) {
                throw ApiException.conflict("M-Pesa code " + code + " is typed twice in this payment");
            }
            // A deposit taken with this same sale may be on the same M-Pesa message.
            Long used = db.value("""
                    SELECT (SELECT count(*) FROM payments WHERE method = 'MPESA'
                                AND (upper(trim(reference)) = :r OR upper(reference) LIKE '% DEPOSIT ' || :r))
                         + (SELECT count(*) FROM lease_receipts WHERE method = 'MPESA' AND upper(trim(reference)) = :r)
                         + (SELECT count(*) FROM customer_ledger WHERE method = 'MPESA' AND upper(trim(reference)) = :r)
                         + (SELECT count(*) FROM container_deposits WHERE method = 'MPESA' AND upper(trim(reference)) = :r
                                AND (cast(:o as uuid) IS NULL OR order_id IS DISTINCT FROM cast(:o as uuid)))""",
                    Long.class, "r", code, "o", orderId);
            if (used > 0) {
                throw ApiException.conflict("M-Pesa code " + code + " was already used for another payment");
            }
        }
        BigDecimal now = sum(extra.stream().map(Line::back).toList());
        BigDecimal total = now.add(givenBackBefore(orderId, customerId));
        if (total.compareTo(PIN_ABOVE) <= 0) {
            return null;
        }
        // A small sale made without internet already happened; it is not held back over the day's total.
        if (offline && !request.has("approval") && now.compareTo(PIN_ABOVE) <= 0) {
            String role = TenantContext.caller().role();
            if (!"OWNER".equals(role) && !"MANAGER".equals(role)) {
                activity.record("MPESA_CHANGE", ActivityLog.CONCERN, "A sale made without internet took today's cash given back for M-Pesa to KES "
                        + grouped(total) + " with no approval", orderId, null, total, null, Map.of());
                return null;
            }
        }
        return approvals.requireManager(request, "giving back KES " + grouped(total) + " in cash today for M-Pesa payments");
    }

    /**
     * Cash already given back for M-Pesa: on this sale, and to this customer today on any screen (sales, their account,
     * their rent), so the limit cannot be split across them.
     */
    private BigDecimal givenBackBefore(UUID orderId, UUID customerId) {
        if (customerId != null) {
            db.list("SELECT pg_advisory_xact_lock(hashtext(:k))", "k", TenantContext.tenantId() + ":mpesa-back:" + customerId);
        }
        ZoneId here = ZoneId.of("Africa/Nairobi");
        return db.value("""
                SELECT coalesce(sum(b), 0) FROM (
                    SELECT p.given_back AS b FROM payments p JOIN orders o ON o.id = p.order_id
                    WHERE p.method = 'MPESA' AND p.given_back > 0
                      AND (p.order_id = cast(:o as uuid) OR (o.customer_id = cast(:c as uuid) AND p.created_at >= :day))
                    UNION ALL SELECT given_back FROM customer_ledger
                    WHERE method = 'MPESA' AND given_back > 0 AND customer_id = cast(:c as uuid) AND created_at >= :day
                    UNION ALL SELECT r.given_back FROM lease_receipts r JOIN leases l ON l.id = r.lease_id
                    WHERE r.method = 'MPESA' AND r.given_back > 0 AND l.customer_id = cast(:c as uuid) AND r.created_at >= :day) x""",
                BigDecimal.class, "o", orderId, "c", customerId,
                "day", Timestamp.from(LocalDate.now(here).atStartOfDay(here).toInstant()));
    }

    /** Every M-Pesa excess goes in the Activity log once it is saved. */
    public void log(List<Line> lines, UUID orderId, String what, String approvedBy) {
        for (Line l : lines) {
            if ("MPESA".equals(l.method()) && l.back() != null && l.back().signum() > 0) {
                activity.record("MPESA_CHANGE", l.back().compareTo(PIN_ABOVE) > 0 ? ActivityLog.CONCERN : ActivityLog.NOTICE,
                        "Gave back KES " + grouped(l.back()) + " in cash for M-Pesa code " + l.reference() + " (received KES "
                                + grouped(l.given()) + ", paid KES " + grouped(l.amount()) + ") for " + what,
                        orderId, null, l.back(), approvedBy, Map.of());
            }
        }
    }

    public UUID openShift() {
        return db.value("SELECT id FROM shifts WHERE user_id = :u AND status = 'OPEN' LIMIT 1", UUID.class);
    }

    /**
     * What a till holds because of this, for the till close and the night summary: M-Pesa excess given back in cash,
     * money taken on customer accounts and rent kept for later (in no payments row), and the cash customers handed over.
     */
    public Map<String, BigDecimal> till(UUID shiftId) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        Map<String, Object> r = db.one("Till", """
                WITH back AS (
                    SELECT given_back FROM payments WHERE shift_id = :s AND method = 'MPESA' AND given_back > 0
                    UNION ALL SELECT given_back FROM customer_ledger WHERE shift_id = :s AND method = 'MPESA' AND given_back > 0
                    UNION ALL SELECT given_back FROM lease_receipts WHERE shift_id = :s AND method = 'MPESA' AND given_back > 0),
                extra AS (
                    SELECT method, -amount AS amount FROM customer_ledger WHERE shift_id = :s AND kind = 'PAYMENT'
                    UNION ALL SELECT method, to_credit FROM lease_receipts WHERE shift_id = :s AND to_credit <> 0),
                cash AS (
                    SELECT given, given_back FROM payments WHERE shift_id = :s AND method = 'CASH' AND given_back > 0
                    UNION ALL SELECT given, given_back FROM customer_ledger WHERE shift_id = :s AND method = 'CASH' AND given_back > 0
                    UNION ALL SELECT given, given_back FROM lease_receipts WHERE shift_id = :s AND method = 'CASH' AND given_back > 0)
                SELECT (SELECT coalesce(sum(given_back), 0) FROM back) AS mpesa_back,
                       (SELECT coalesce(sum(amount), 0) FROM extra WHERE method = 'CASH') AS account_cash,
                       (SELECT coalesce(sum(amount), 0) FROM extra WHERE method = 'MPESA') AS account_mpesa,
                       (SELECT coalesce(sum(amount), 0) FROM extra WHERE method = 'CARD') AS account_card,
                       (SELECT coalesce(sum(given), 0) FROM cash) AS cash_given,
                       (SELECT coalesce(sum(given_back), 0) FROM cash) AS change_given""", "s", shiftId);
        out.put("mpesaGivenBack", (BigDecimal) r.get("mpesaBack"));
        out.put("accountCash", (BigDecimal) r.get("accountCash"));
        out.put("accountMpesa", (BigDecimal) r.get("accountMpesa"));
        out.put("accountCard", (BigDecimal) r.get("accountCard"));
        out.put("cashGiven", (BigDecimal) r.get("cashGiven"));
        out.put("changeGiven", (BigDecimal) r.get("changeGiven"));
        return out;
    }

    public static BigDecimal sum(List<BigDecimal> values) {
        return values.stream().filter(v -> v != null).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private static String grouped(BigDecimal v) {
        return String.format("%,d", v.setScale(0, RoundingMode.HALF_UP).longValue());
    }
}
