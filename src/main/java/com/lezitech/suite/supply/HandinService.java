package com.lezitech.suite.supply;

import com.lezitech.suite.activity.ActivityLog;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.crm.CrmController;
import com.lezitech.suite.sales.OrderService;
import com.lezitech.suite.stock.StockService;
import com.lezitech.suite.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Supply phase 2. The store weighs back what the clerks sent back, the office counts the cash the driver hands in, the
 * owner settles any gap (from his wage, paid now, or let go), and then the office releases the round: only then is the
 * cash recorded as payments on the orders. Every handover has two names, and the driver is never one of them for his own round.
 */
@Service
@Transactional
public class HandinService {

    private static final Set<String> HOW = Set.of("WAGE", "PAID_NOW", "LET_GO");

    private final Db db;
    private final ActivityLog activity;
    private final StockService stock;
    private final OrderService orders;
    private final CrmController crm;

    private final com.lezitech.suite.sales.CashGiven cashGiven;

    public HandinService(Db db, ActivityLog activity, StockService stock, OrderService orders, CrmController crm,
                         com.lezitech.suite.sales.CashGiven cashGiven) {
        this.cashGiven = cashGiven;
        this.db = db;
        this.activity = activity;
        this.stock = stock;
        this.orders = orders;
        this.crm = crm;
    }

    // ---------------- helpers ----------------

    private static UUID uuid(Object o) {
        return o == null ? null : UUID.fromString(o.toString());
    }

    private static BigDecimal dec(Object o) {
        return o == null ? BigDecimal.ZERO : (BigDecimal) o;
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private static String kes(BigDecimal v) {
        return "KES " + v.setScale(0, RoundingMode.HALF_UP).toPlainString();
    }

    private Map<String, Object> runLock(UUID id) {
        return db.one("Round", "SELECT * FROM delivery_runs WHERE id = :id FOR UPDATE", "id", id);
    }

    private void notDriver(Map<String, Object> run, String what) {
        if (TenantContext.userId().toString().equals(String.valueOf(run.get("driverUserId")))) {
            throw ApiException.forbidden("You cannot " + what + " on your own round. Someone else must do it.");
        }
    }

    /** The round is back and went out: the stage where goods are weighed, cash counted and gaps settled. */
    private void requireBack(Map<String, Object> run) {
        if ("CLOSED".equals(run.get("status"))) {
            throw ApiException.conflict("This round was already released");
        }
        if ("BACK".equals(run.get("status")) && Boolean.FALSE.equals(run.get("handinRequired"))) {
            throw ApiException.conflict("This round is from before the hand-in, so there is nothing to count, settle or release");
        }
        if (!"BACK".equals(run.get("status")) || run.get("acceptedAt") == null) {
            throw ApiException.bad("This round is not back yet");
        }
    }

    private static boolean weighs(Map<String, Object> run) {
        return Boolean.TRUE.equals(run.get("weighReturns"));
    }

    /** What each item on the round came to: loaded, delivered, sent back, weighed back, and the price it sold at. */
    private List<Map<String, Object>> chain(UUID runId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> l : db.list("""
                SELECT rl.item_id, rl.name, coalesce(rl.qty_loaded, rl.qty_planned) AS loaded, rl.qty_returned, i.unit,
                       coalesce((SELECT sum(sl.qty_received) FROM delivery_stop_lines sl JOIN delivery_stops s ON s.id = sl.stop_id
                                 WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND s.status IN ('CONFIRMED', 'PART')), 0) AS delivered,
                       coalesce((SELECT sum(sl.qty_sent_back) FROM delivery_stop_lines sl JOIN delivery_stops s ON s.id = sl.stop_id
                                 WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND s.status IN ('CONFIRMED', 'PART')), 0) AS sent_back,
                       coalesce(nullif((SELECT sum(sl.qty_sent * coalesce(ol.unit_price, 0)) / nullif(sum(sl.qty_sent), 0)
                                 FROM delivery_stop_lines sl JOIN delivery_stops s ON s.id = sl.stop_id
                                 LEFT JOIN order_lines ol ON ol.id = sl.order_line_id
                                 WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND s.status <> 'CANCELLED'), 0), nullif(i.price, 0), 0) AS price
                FROM delivery_run_lines rl LEFT JOIN items i ON i.id = rl.item_id
                WHERE rl.run_id = :r ORDER BY rl.name, rl.id""", "r", runId)) {
            out.add(l);
        }
        return out;
    }

    private boolean returnsNeeded(Map<String, Object> run, List<Map<String, Object>> chain) {
        return weighs(run) && chain.stream().anyMatch(c -> dec(c.get("sentBack")).signum() > 0);
    }

    private static boolean returnsDone(Map<String, Object> run, boolean needed) {
        return !needed || run.get("returnedAt") != null;
    }

    private List<Map<String, Object>> goodsGap(Map<String, Object> run, List<Map<String, Object>> chain, boolean returnsDone) {
        List<Map<String, Object>> gaps = new ArrayList<>();
        for (Map<String, Object> c : chain) {
            BigDecimal price = dec(c.get("price"));
            BigDecimal missing = dec(c.get("loaded")).subtract(dec(c.get("delivered"))).subtract(dec(c.get("sentBack")));
            if (missing.signum() > 0) {
                gaps.add(gap(c, missing, price, "MISSING"));
            }
            if (weighs(run) && returnsDone && run.get("returnedAt") != null) {
                BigDecimal not = dec(c.get("sentBack")).subtract(dec(c.get("qtyReturned")));
                if (not.signum() > 0) {
                    gaps.add(gap(c, not, price, "NOT_RETURNED"));
                }
            }
        }
        return gaps;
    }

    private List<Map<String, Object>> goodsGapOf(Map<String, Object> run) {
        List<Map<String, Object>> chain = chain(uuid(run.get("id")));
        return goodsGap(run, chain, returnsDone(run, returnsNeeded(run, chain)));
    }

    /** The name of an item whose gap cannot be valued (no price on the order or on the item), or null. */
    private static String unpriced(List<Map<String, Object>> chain, List<Map<String, Object>> gaps) {
        for (Map<String, Object> g : gaps) {
            for (Map<String, Object> c : chain) {
                if (String.valueOf(c.get("itemId")).equals(String.valueOf(g.get("itemId"))) && dec(c.get("price")).signum() <= 0) {
                    return String.valueOf(c.get("name"));
                }
            }
        }
        return null;
    }

    private static Map<String, Object> gap(Map<String, Object> c, BigDecimal qty, BigDecimal price, String kind) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("itemId", c.get("itemId"));
        g.put("name", c.get("name"));
        g.put("unit", c.get("unit"));
        g.put("qty", qty.doubleValue());
        g.put("value", money(qty.multiply(price)).doubleValue());
        g.put("kind", kind);
        return g;
    }

    private BigDecimal settled(UUID runId, String what) {
        return db.value("SELECT coalesce(sum(amount), 0) FROM delivery_settlements WHERE run_id = :r AND what = :w",
                BigDecimal.class, "r", runId, "w", what);
    }

    // ---------------- the settings ----------------

    public Map<String, Object> settings() {
        return Map.of("weighReturns", weighReturnsOn());
    }

    public Map<String, Object> saveSettings(Map<String, Object> body) {
        TenantContext.requireRole();
        if (!(body.get("weighReturns") instanceof Boolean on)) {
            throw ApiException.bad("Say yes or no for weighing returns back at the store");
        }
        db.exec("UPDATE tenants SET settings = settings || jsonb_build_object('weighReturns', cast(:v as boolean)) WHERE id = :t", "v", on);
        return Map.of("weighReturns", on);
    }

    boolean weighReturnsOn() {
        String v = db.value("SELECT settings->>'weighReturns' FROM tenants WHERE id = :t", String.class);
        return !"false".equals(v);
    }

    // ---------------- returns weighed back ----------------

    public Map<String, Object> returns(UUID runId, Map<String, Object> body) {
        Map<String, Object> run = runLock(runId);
        notDriver(run, "weigh the returns");
        requireBack(run);
        if (!weighs(run)) {
            throw ApiException.bad("This round does not weigh returns. Its sent-back goods went into stock when the client confirmed.");
        }
        if (run.get("returnedAt") != null) {
            throw ApiException.conflict("The returns for this round were already weighed");
        }
        List<Map<String, Object>> chain = chain(runId);
        Map<String, BigDecimal> given = new LinkedHashMap<>();
        if (body.get("lines") instanceof List<?> l) {
            for (Object x : l) {
                if (!(x instanceof Map<?, ?> m) || m.get("itemId") == null) {
                    throw ApiException.bad("A line is missing its item");
                }
                BigDecimal q;
                try {
                    q = new BigDecimal(String.valueOf(m.get("qtyReturned")));
                } catch (NumberFormatException e) {
                    throw ApiException.bad("Type how many came back");
                }
                if (q.signum() < 0 || q.stripTrailingZeros().scale() > 3 || q.compareTo(new BigDecimal("100000000")) > 0) {
                    throw ApiException.bad("That is not a proper amount");
                }
                if (given.put(m.get("itemId").toString().toLowerCase(), q) != null) {
                    throw ApiException.bad("An item is listed twice");
                }
            }
        }
        Set<String> known = new java.util.HashSet<>();
        for (Map<String, Object> c : chain) {
            known.add(c.get("itemId").toString().toLowerCase());
        }
        for (String k : given.keySet()) {
            if (!known.contains(k)) {
                throw ApiException.bad("An item in the list is not on this round");
            }
        }
        TenantContext.Caller me = TenantContext.caller();
        for (Map<String, Object> c : chain) {
            String key = c.get("itemId").toString().toLowerCase();
            BigDecimal sentBack = dec(c.get("sentBack"));
            if (sentBack.signum() > 0 && !given.containsKey(key)) {
                throw ApiException.bad("Weigh " + c.get("name") + ". The clients sent back " + plain(sentBack));
            }
            BigDecimal back = given.getOrDefault(key, BigDecimal.ZERO);
            if (back.compareTo(sentBack) > 0) {
                throw ApiException.bad("More than the clients sent back for " + c.get("name") + " (" + plain(sentBack) + ")");
            }
            db.exec("UPDATE delivery_run_lines SET qty_returned = :q WHERE run_id = :r AND item_id = :i", "q", back, "r", runId, "i", c.get("itemId"));
            // Into stock where the sale was, line by line, up to what each client sent back.
            BigDecimal left = back;
            for (Map<String, Object> sl : db.list("""
                    SELECT sl.qty_sent_back, s.note_no, coalesce(ol.pack_size, 1) AS pack_size, o.location_id
                    FROM delivery_stop_lines sl JOIN delivery_stops s ON s.id = sl.stop_id JOIN orders o ON o.id = s.order_id
                    LEFT JOIN order_lines ol ON ol.id = sl.order_line_id
                    WHERE s.run_id = :r AND sl.item_id = :i AND s.status IN ('CONFIRMED', 'PART') AND sl.qty_sent_back > 0
                    ORDER BY s.sort, sl.pos""", "r", runId, "i", c.get("itemId"))) {
                if (left.signum() <= 0) {
                    break;
                }
                BigDecimal part = left.min(dec(sl.get("qtySentBack")));
                UUID at = sl.get("locationId") == null ? stock.defaultLocation() : uuid(sl.get("locationId"));
                String dn = "DN-" + sl.get("noteNo");
                stock.move(uuid(c.get("itemId")), at, part.multiply(dec(sl.get("packSize"))), "DELIVERY_RETURNED", dn,
                        "Weighed back at the store from the round of " + run.get("runDate"), true);
                left = left.subtract(part);
            }
            BigDecimal notBack = sentBack.subtract(back);
            if (notBack.signum() > 0) {
                BigDecimal value = money(notBack.multiply(dec(c.get("price"))));
                activity.record("RETURN_SHORT", ActivityLog.CONCERN,
                        me.name() + " weighed back " + plain(back) + " of " + plain(sentBack) + " x " + c.get("name") + " from " + run.get("driverName")
                                + "'s round of " + run.get("runDate") + ". " + plain(notBack) + " did not come back (" + kes(value) + "). Ask "
                                + run.get("driverName") + " about it.",
                        null, uuid(c.get("itemId")), value, null,
                        Map.of("roundId", runId.toString(), "driver", String.valueOf(run.get("driverName")), "sentBack", sentBack, "returned", back));
            }
        }
        db.exec("UPDATE delivery_runs SET returned_by = :u, returned_by_name = :n, returned_at = clock_timestamp() WHERE id = :id",
                "n", me.name(), "id", runId);
        // The storekeeper is told it is done, not shown the gaps.
        if (Set.of("OWNER", "MANAGER", "ACCOUNTANT").contains(me.role())) {
            return handin(runId);
        }
        return Map.of("returnsDone", true, "returnedByName", me.name());
    }

    // ---------------- the office counts the cash ----------------

    public Map<String, Object> count(UUID runId, Map<String, Object> body) {
        Map<String, Object> run = runLock(runId);
        notDriver(run, "count the cash");
        requireBack(run);
        if (settled(runId, "CASH").signum() > 0) {
            throw ApiException.conflict("This gap was already settled. A recount would change it.");
        }
        BigDecimal counted;
        try {
            counted = new BigDecimal(String.valueOf(body.get("counted")));
        } catch (NumberFormatException e) {
            throw ApiException.bad("Type the cash you counted");
        }
        if (counted.signum() < 0 || counted.scale() > 2 && counted.stripTrailingZeros().scale() > 2 || counted.compareTo(new BigDecimal("1000000000")) > 0) {
            throw ApiException.bad("That is not a proper amount of cash");
        }
        counted = money(counted);
        TenantContext.Caller me = TenantContext.caller();
        db.exec("UPDATE delivery_runs SET counted_cash = :c, counted_by = :u, counted_by_name = :n, counted_at = clock_timestamp() WHERE id = :id",
                "c", counted, "n", me.name(), "id", runId);
        BigDecimal expected = expected(runId);
        BigDecimal diff = counted.subtract(expected);
        String driver = String.valueOf(run.get("driverName"));
        Map<String, Object> detail = Map.of("roundId", runId.toString(), "driver", driver, "expected", expected, "counted", counted);
        if (diff.signum() < 0) {
            activity.record("CASH_SHORT", ActivityLog.CONCERN,
                    me.name() + " counted " + kes(counted) + " from " + driver + "'s round of " + run.get("runDate") + ". It should be " + kes(expected)
                            + ", so " + kes(diff.negate()) + " is short. Ask " + driver + " about it.",
                    null, null, diff.negate(), null, detail);
        } else if (diff.signum() > 0) {
            activity.record("CASH_OVER", ActivityLog.NOTICE,
                    me.name() + " counted " + kes(counted) + " from " + driver + "'s round of " + run.get("runDate") + ". It should be " + kes(expected)
                            + ", so " + kes(diff) + " is over.",
                    null, null, diff, null, detail);
        } else {
            activity.record("ROUND_COUNTED", ActivityLog.INFO,
                    me.name() + " counted " + kes(counted) + " from " + driver + "'s round of " + run.get("runDate") + ". It matches.",
                    null, null, counted, null, detail);
        }
        return handin(runId);
    }

    private BigDecimal expected(UUID runId) {
        return money(db.value("SELECT coalesce(sum(cash_collected), 0) FROM delivery_stops WHERE run_id = :r", BigDecimal.class, "r", runId));
    }

    // ---------------- the owner settles a gap ----------------

    public Map<String, Object> settle(UUID runId, Map<String, Object> body) {
        TenantContext.requireRole();
        if (!"OWNER".equals(TenantContext.caller().role())) {
            throw ApiException.forbidden("Only the owner can settle a gap.");
        }
        Map<String, Object> run = runLock(runId);
        notDriver(run, "settle a gap");
        requireBack(run);
        String what = String.valueOf(body.get("what")).toUpperCase();
        String how = String.valueOf(body.get("how")).toUpperCase();
        if (!"CASH".equals(what) && !"GOODS".equals(what)) {
            throw ApiException.bad("Say if the gap is cash or goods");
        }
        if (!HOW.contains(how)) {
            throw ApiException.bad("Say how it is settled: from his next wage, paid now, or let go");
        }
        BigDecimal amount;
        try {
            amount = new BigDecimal(String.valueOf(body.get("amount")));
        } catch (NumberFormatException e) {
            throw ApiException.bad("Type the amount");
        }
        if (amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 2) {
            throw ApiException.bad("Type an amount above zero");
        }
        amount = money(amount);
        String reason = body.get("reason") == null ? "" : body.get("reason").toString().trim();
        String reference = body.get("reference") == null ? "" : body.get("reference").toString().trim();
        if (reason.length() > 300 || reference.length() > 60) {
            throw ApiException.bad("The reason or the reference is too long");
        }
        String method = body.get("method") == null ? "" : body.get("method").toString().trim().toUpperCase();
        if (method.isEmpty()) {
            method = reference.isEmpty() ? "CASH" : "MPESA";
        }
        if (!method.equals("CASH") && !method.equals("MPESA")) {
            throw ApiException.bad("Say if he paid in cash or by M-Pesa");
        }
        if ("PAID_NOW".equals(how) && "MPESA".equals(method) && reference.isEmpty()) {
            throw ApiException.bad("Type the M-Pesa code");
        }
        if ("LET_GO".equals(how) && reason.isEmpty()) {
            throw ApiException.bad("Say why you are letting it go");
        }
        Map<String, Object> now = handinFor(run);
        Object leftNow = now.get("CASH".equals(what) ? "cashLeft" : "goodsLeft");
        if ("CASH".equals(what) && run.get("countedAt") == null) {
            throw ApiException.bad("Count the cash first");
        }
        if ("GOODS".equals(what) && !Boolean.TRUE.equals(now.get("returnsDone"))) {
            throw ApiException.bad("Weigh the returns first");
        }
        BigDecimal left = leftNow == null ? BigDecimal.ZERO : BigDecimal.valueOf(((Number) leftNow).doubleValue()).setScale(2, RoundingMode.HALF_UP);
        if (amount.compareTo(left) > 0) {
            throw ApiException.bad("That is more than what is left to settle (" + kes(left) + ")");
        }
        TenantContext.Caller me = TenantContext.caller();
        String driver = String.valueOf(run.get("driverName"));
        String label = "CASH".equals(what) ? "cash short" : "goods missing";
        UUID debt = null;
        if ("WAGE".equals(how)) {
            // The same book the waiters' shortages go in: it stays on his account until it is taken from his wage.
            debt = db.insert("""
                    INSERT INTO staff_debts (tenant_id, user_id, kind, amount, note, by_user)
                    VALUES (:t, :w, 'SHORTAGE', :a, :note, :u) RETURNING id""",
                    "w", run.get("driverUserId"), "a", amount,
                    "note", clip("Round " + run.get("runDate") + (run.get("vehicle") == null ? "" : " " + run.get("vehicle")) + ": " + label, 300));
        }
        db.exec("""
                INSERT INTO delivery_settlements (tenant_id, run_id, what, how, amount, reason, reference, method, debt_id, by_user, by_name)
                VALUES (:t, :r, :w, :h, :a, :why, :ref, :meth, :debt, :u, :n)""",
                "meth", "PAID_NOW".equals(how) ? method : null,
                "r", runId, "w", what, "h", how, "a", amount, "why", reason.isEmpty() ? null : reason,
                "ref", reference.isEmpty() ? null : reference, "debt", debt, "n", me.name());
        String sum = kes(amount) + " of " + label + " on " + driver + "'s round of " + run.get("runDate");
        Map<String, Object> detail = Map.of("roundId", runId.toString(), "driver", driver, "what", what, "how", how);
        if ("LET_GO".equals(how)) {
            activity.record("GAP_LET_GO", ActivityLog.CONCERN, me.name() + " let go " + sum + ": " + reason, null, null, amount, null, detail);
        } else if ("WAGE".equals(how)) {
            activity.record("GAP_TO_WAGE", ActivityLog.NOTICE, me.name() + " put " + sum + " to come from his next wage", null, null, amount, null, detail);
        } else {
            activity.record("GAP_PAID_NOW", ActivityLog.INFO, driver + " paid " + sum + " now" + (reference.isEmpty() ? "" : " (" + reference + ")"),
                    null, null, amount, null, detail);
        }
        return handin(runId);
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    // ---------------- release ----------------

    public Map<String, Object> release(UUID runId) {
        Map<String, Object> run = runLock(runId);
        notDriver(run, "release the round");
        requireBack(run);
        Map<String, Object> now = handinFor(run);
        if (run.get("countedAt") == null) {
            throw ApiException.bad("Count the cash the driver handed in first");
        }
        if (!Boolean.TRUE.equals(now.get("returnsDone"))) {
            throw ApiException.bad("The store must weigh the returns back first");
        }
        if (((Number) now.get("cashLeft")).doubleValue() > 0 || ((Number) now.get("goodsLeft")).doubleValue() > 0) {
            throw ApiException.bad("There is a gap that is not settled yet. The owner must settle it first");
        }
        String unpriced = unpriced(chain(runId), goodsGapOf(run));
        if (unpriced != null) {
            throw ApiException.bad("Set a price for " + unpriced + " so the gap can be valued.");
        }
        TenantContext.Caller me = TenantContext.caller();
        List<Map<String, Object>> stops = db.list("""
                SELECT id, note_no, order_id, customer_name, cash_collected, cash_given, cash_given_back FROM delivery_stops
                WHERE run_id = :r AND cash_collected > 0 ORDER BY sort""", "r", runId);
        if (!stops.isEmpty() && db.value("SELECT count(*) FROM shifts WHERE user_id = :u AND status = 'OPEN'", Long.class) == 0) {
            throw ApiException.conflict("Open your till first, the cash goes into it.");
        }
        int n = db.exec("""
                UPDATE delivery_runs SET status = 'CLOSED', released_by = :u, released_by_name = :n, released_at = clock_timestamp()
                WHERE id = :id AND status = 'BACK'""", "n", me.name(), "id", runId);
        if (n == 0) {
            throw ApiException.conflict("This round was already released");
        }
        // Where the money really is. Only what reaches this person's drawer is CASH on his till; the rest is named for what it is.
        List<Object[]> pools = new ArrayList<>();
        BigDecimal counted = dec(run.get("countedCash"));
        pools.add(new Object[]{"CASH", counted.min(expected(runId)), null});
        List<Map<String, Object>> sets = db.list("SELECT * FROM delivery_settlements WHERE run_id = :r AND what = 'CASH' ORDER BY created_at, id", "r", runId);
        for (Map<String, Object> st : sets) {
            if ("PAID_NOW".equals(st.get("how"))) {
                pools.add(new Object[]{"MPESA".equals(st.get("method")) ? "MPESA" : "CASH", dec(st.get("amount")), st.get("reference")});
            }
        }
        for (String how : List.of("WAGE", "LET_GO")) {
            BigDecimal sum = BigDecimal.ZERO;
            for (Map<String, Object> st : sets) {
                if (how.equals(st.get("how"))) {
                    sum = sum.add(dec(st.get("amount")));
                }
            }
            pools.add(new Object[]{"WAGE".equals(how) ? "WAITER" : "LET_GO", sum, null});
        }
        // Every order first, then every typed code together: the same order as a sale paid at the till.
        stops.stream().map(s -> uuid(s.get("orderId"))).filter(java.util.Objects::nonNull).sorted()
                .forEach(o -> db.list("SELECT id FROM orders WHERE id = :o FOR UPDATE", "o", o));
        cashGiven.lockCodes(pools.stream().filter(x -> "MPESA".equals(x[0])).map(x -> x[2] == null ? null : String.valueOf(x[2])).toList());
        // Cash and M-Pesa first, then wage, then let go; each stop takes from the front, in stop order.
        pools.sort(java.util.Comparator.comparingInt(x -> List.of("CASH", "MPESA", "WAITER", "LET_GO").indexOf((String) x[0])));
        for (Map<String, Object> s : stops) {
            BigDecimal collected = dec(s.get("cashCollected"));
            String dn = "DN-" + s.get("noteNo");
            UUID orderId = uuid(s.get("orderId"));
            Map<String, Object> o = db.one("Order", "SELECT status, customer_id, total, paid FROM orders WHERE id = :o FOR UPDATE", "o", orderId);
            // What the order still needs comes first: only that much is taken from the pools, so money that is really in the
            // drawer is never charged to the driver's wage or let go on a later stop.
            BigDecimal room = BigDecimal.ZERO;
            if ("OPEN".equals(o.get("status"))) {
                room = dec(o.get("total")).subtract(dec(o.get("paid"))).max(BigDecimal.ZERO);
            } else if ("CREDIT".equals(o.get("status")) && o.get("customerId") != null) {
                room = dec(o.get("total"));
            }
            BigDecimal cash = collected.min(room);
            List<Object[]> parts = new ArrayList<>();
            for (Object[] pool : pools) {
                BigDecimal take = cash.min((BigDecimal) pool[1]);
                if (take.signum() > 0) {
                    parts.add(new Object[]{pool[0], take, pool[2]});
                    pool[1] = ((BigDecimal) pool[1]).subtract(take);
                    cash = cash.subtract(take);
                }
            }
            BigDecimal applied = BigDecimal.ZERO;
            List<Map<String, Object>> pay = new ArrayList<>();
            for (Object[] part : parts) {
                BigDecimal x = (BigDecimal) part[1];
                applied = applied.add(x);
                if ("OPEN".equals(o.get("status"))) {
                    Map<String, Object> one = new java.util.HashMap<>();
                    one.put("method", part[0]);
                    one.put("amount", x);
                    if (part[2] != null) {
                        one.put("reference", part[2]);
                    }
                    pay.add(one);
                } else {
                    orders.payOnAccountFromRound(orderId, uuid(o.get("customerId")), (String) part[0], x, part[2] == null ? null : String.valueOf(part[2]),
                            "Paid to the driver, round " + dn);
                }
            }
            if (!pay.isEmpty()) {
                // What the client handed the driver goes on the cash payment, with the change the driver gave back.
                BigDecimal back = dec(s.get("cashGivenBack"));
                if (back.signum() > 0) {
                    pay.stream().filter(x -> "CASH".equals(x.get("method"))).findFirst()
                            .ifPresent(x -> x.put("amount", ((BigDecimal) x.get("amount")).add(back)));
                }
                orders.payFromRound(orderId, pay, applied);
            }
            BigDecimal unapplied = collected.subtract(applied);
            if (unapplied.signum() > 0) {
                boolean live = "OPEN".equals(o.get("status")) || "CREDIT".equals(o.get("status"));
                activity.record("ROUND_CASH_UNAPPLIED", ActivityLog.CONCERN,
                        kes(unapplied) + " of the money " + run.get("driverName") + " collected on " + dn + " (" + s.get("customerName")
                                + ") was not put on the order, " + (live ? "it is more than the order still needs" : "the order was already paid or changed")
                                + ". Check it.",
                        orderId, null, unapplied, null, Map.of("roundId", runId.toString(), "noteNo", dn));
            }
        }
        // Money the driver paid for missing goods reaches this person's till as a cash-in row: not a sale, no tax, no stock.
        for (Map<String, Object> st : db.list("SELECT * FROM delivery_settlements WHERE run_id = :r AND what = 'GOODS' AND how = 'PAID_NOW' ORDER BY created_at, id", "r", runId)) {
            db.exec("""
                    INSERT INTO shift_cash_in (tenant_id, shift_id, amount, method, reference, reason, run_id, created_by)
                    VALUES (:t, (SELECT id FROM shifts WHERE user_id = :u AND status = 'OPEN' LIMIT 1), :a, :m, :ref, :why, :r, :u)""",
                    "a", st.get("amount"), "m", "MPESA".equals(st.get("method")) ? "MPESA" : "CASH", "ref", st.get("reference"),
                    "why", "Missing goods paid by " + run.get("driverName") + ", round " + run.get("runDate"), "r", runId);
        }
        activity.record("ROUND_RELEASED", ActivityLog.INFO,
                me.name() + " released " + run.get("driverName") + "'s round of " + run.get("runDate") + ". The cash is recorded on the orders."
                       ,
                null, null, null, null, Map.of("roundId", runId.toString(), "driver", String.valueOf(run.get("driverName"))));
        return handin(runId);
    }

    // ---------------- the hand-in page ----------------

    public Map<String, Object> handin(UUID runId) {
        Map<String, Object> run = db.one("Round", "SELECT * FROM delivery_runs WHERE id = :id", "id", runId);
        boolean driver = TenantContext.userId().toString().equals(String.valueOf(run.get("driverUserId")));
        if (!driver && "STOREKEEPER".equals(TenantContext.caller().role())) {
            // The storekeeper sees only what he has to weigh and what he weighed: no cash, gaps or settlements.
            List<Map<String, Object>> chain = chain(runId);
            boolean needed = returnsNeeded(run, chain);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("status", RoundsService.shownStatus(run));
            view.put("handinRequired", run.get("handinRequired"));
            view.put("returnsNeeded", needed);
            view.put("returnsDone", returnsDone(run, needed));
            view.put("returnedByName", run.get("returnedByName"));
            List<Map<String, Object>> lines = new ArrayList<>();
            for (Map<String, Object> c : chain) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("itemId", c.get("itemId"));
                m.put("name", c.get("name"));
                m.put("unit", c.get("unit"));
                m.put("sentBack", dec(c.get("sentBack")).doubleValue());
                m.put("returned", c.get("qtyReturned") == null ? null : dec(c.get("qtyReturned")).doubleValue());
                lines.add(m);
            }
            view.put("lines", lines);
            view.put("expectedCash", null);
            view.put("goodsGap", null);
            view.put("settlements", null);
            return view;
        }
        if (!driver && !Set.of("OWNER", "MANAGER", "ACCOUNTANT").contains(TenantContext.caller().role())) {
            throw ApiException.forbidden("Your job cannot see the hand-in.");
        }
        if ("RIDER".equals(TenantContext.caller().role()) && !driver) {
            throw ApiException.forbidden("Only the driver of this round can see this.");
        }
        Map<String, Object> full = handinFor(run);
        if (!driver) {
            return full;
        }
        // The driver sees what to hand in and when it was released, not the gaps.
        Map<String, Object> mine = new LinkedHashMap<>();
        for (String k : List.of("status", "handinRequired", "expectedCash", "stops", "returnsNeeded", "returnsDone", "returnedByName", "releasedByName", "releasedAt")) {
            mine.put(k, full.get(k));
        }
        // What was settled against him, so he knows; not the counts or the gaps.
        List<Map<String, Object>> his = new ArrayList<>();
        for (Object x : (List<?>) full.get("settlements")) {
            Map<?, ?> st = (Map<?, ?>) x;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("what", st.get("what"));
            m.put("how", st.get("how"));
            m.put("amount", st.get("amount"));
            m.put("reason", st.get("reason"));
            his.add(m);
        }
        mine.put("settlements", his);
        mine.put("canRelease", false);
        return mine;
    }

    private Map<String, Object> handinFor(Map<String, Object> run) {
        UUID runId = uuid(run.get("id"));
        BigDecimal expected = expected(runId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", RoundsService.shownStatus(run));
        out.put("handinRequired", run.get("handinRequired"));
        out.put("expectedCash", expected.doubleValue());
        List<Map<String, Object>> stops = new ArrayList<>();
        for (Map<String, Object> s : db.list("""
                SELECT note_no, customer_name, cash_collected FROM delivery_stops WHERE run_id = :r AND status <> 'CANCELLED' ORDER BY sort""", "r", runId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("noteNo", "DN-" + s.get("noteNo"));
            m.put("customerName", s.get("customerName"));
            m.put("cash", dec(s.get("cashCollected")).doubleValue());
            stops.add(m);
        }
        out.put("stops", stops);
        BigDecimal counted = run.get("countedCash") == null ? null : (BigDecimal) run.get("countedCash");
        BigDecimal cashGap = counted == null ? null : expected.subtract(counted);
        out.put("countedCash", counted == null ? null : counted.doubleValue());
        out.put("countedByName", run.get("countedByName"));
        out.put("countedAt", run.get("countedAt"));
        out.put("cashGap", cashGap == null ? null : cashGap.doubleValue());
        List<Map<String, Object>> chain = chain(runId);
        boolean needed = returnsNeeded(run, chain);
        boolean done = returnsDone(run, needed);
        out.put("returnsNeeded", needed);
        out.put("returnsDone", done);
        out.put("returnedByName", run.get("returnedByName"));
        List<Map<String, Object>> gaps = new ArrayList<>();
        BigDecimal goodsValue = BigDecimal.ZERO;
        if (run.get("acceptedAt") != null && ("BACK".equals(run.get("status")) || "CLOSED".equals(run.get("status")))) {
            gaps = goodsGap(run, chain, done);
            for (Map<String, Object> g : gaps) {
                goodsValue = goodsValue.add(BigDecimal.valueOf(((Number) g.get("value")).doubleValue()));
            }
        }
        out.put("goodsGap", gaps);
        out.put("goodsGapValue", money(goodsValue).doubleValue());
        List<Map<String, Object>> sets = new ArrayList<>();
        for (Map<String, Object> s : db.list("SELECT * FROM delivery_settlements WHERE run_id = :r ORDER BY created_at, id", "r", runId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.get("id"));
            m.put("what", s.get("what"));
            m.put("how", s.get("how"));
            m.put("amount", dec(s.get("amount")).doubleValue());
            m.put("reason", s.get("reason"));
            m.put("reference", s.get("reference"));
            m.put("byName", s.get("byName"));
            m.put("at", s.get("createdAt"));
            sets.add(m);
        }
        out.put("settlements", sets);
        BigDecimal cashLeft = cashGap == null ? BigDecimal.ZERO : cashGap.max(BigDecimal.ZERO).subtract(settled(runId, "CASH")).max(BigDecimal.ZERO);
        BigDecimal goodsLeft = money(goodsValue).subtract(settled(runId, "GOODS")).max(BigDecimal.ZERO);
        out.put("cashLeft", cashGap == null ? null : cashLeft.doubleValue());
        out.put("goodsLeft", goodsLeft.doubleValue());
        boolean back = "BACK".equals(run.get("status")) && run.get("acceptedAt") != null && !Boolean.FALSE.equals(run.get("handinRequired"));
        boolean mineRound = TenantContext.userId().toString().equals(String.valueOf(run.get("driverUserId")));
        out.put("canRelease", back && !mineRound && counted != null && done && unpriced(chain, gaps) == null && cashLeft.signum() == 0 && goodsLeft.signum() == 0
                && Set.of("OWNER", "MANAGER").contains(TenantContext.caller().role()));
        out.put("releasedByName", run.get("releasedByName"));
        out.put("releasedAt", run.get("releasedAt"));
        // Settle needs a number even before the count; the page reads cashLeft as null until then.
        if (cashGap == null) {
            out.put("cashLeft", null);
        }
        return out;
    }
}
