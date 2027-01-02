package com.lezitech.suite.sales;

import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Body;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.tenant.TenantContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Transactional
public class OrderController {

    @org.springframework.beans.factory.annotation.Autowired
    private com.lezitech.suite.restaurant.KitchenService kitchenEstimates;

    @org.springframework.beans.factory.annotation.Autowired
    private com.lezitech.suite.empties.Empties empties;

    private final Db db;
    private final OrderService orders;
    private final ApprovalService approvals;
    @org.springframework.beans.factory.annotation.Autowired
    private com.lezitech.suite.activity.ActivityLog activity;
    @org.springframework.beans.factory.annotation.Autowired
    private ManagerRequestService requests;
    @org.springframework.beans.factory.annotation.Autowired
    private com.lezitech.suite.config.AccessPolicy access;

    public OrderController(Db db, OrderService orders, ApprovalService approvals) {
        this.db = db;
        this.orders = orders;
        this.approvals = approvals;
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String status,
                                          @RequestParam(required = false) String kind,
                                          @RequestParam(required = false) String q,
                                          @RequestParam(required = false) LocalDate from,
                                          @RequestParam(required = false) LocalDate to) {
        return db.list("""
                SELECT o.id, o.number, o.kind, o.channel, o.status, o.total, o.paid, o.created_at, o.closed_at, o.offline,
                       t.label AS table_label, o.customer_name, u.name AS user_name,
                       (SELECT string_agg(DISTINCT p.method, ', ') FROM payments p WHERE p.order_id = o.id AND p.amount <> 0) AS methods,
                       (SELECT count(*) FROM order_lines l WHERE l.order_id = o.id) AS line_count
                FROM (
                    -- The 500 newest first; the per-bill details below are then worked out for those 500 only.
                    SELECT o.*, c.name AS customer_name FROM orders o LEFT JOIN customers c ON c.id = o.customer_id
                    WHERE (cast(:status as text) IS NULL OR o.status = cast(:status as text))
                      AND (cast(:kind as text) IS NULL OR o.kind = cast(:kind as text))
                      AND (cast(:q as text) IS NULL OR c.name ILIKE '%' || cast(:q as text) || '%' OR o.number::text = cast(:q as text)
                           OR o.id IN (SELECT p.order_id FROM payments p WHERE p.tenant_id=:t AND p.method='MPESA'
                               AND upper(p.reference) IN (upper(trim(cast(:q as text))), 'BOOKING DEPOSIT ' || upper(trim(cast(:q as text))))))
                      AND (cast(:from as date) IS NULL OR o.created_at >= cast(:from as date))
                      AND (cast(:to as date) IS NULL OR o.created_at < cast(:to as date) + 1)
                    ORDER BY o.created_at DESC LIMIT 500) o
                LEFT JOIN dining_tables t ON t.id = o.table_id LEFT JOIN users u ON u.id = o.user_id
                ORDER BY o.created_at DESC""",
                "status", blank(status), "kind", blank(kind), "q", blank(q), "from", from, "to", to);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return orders.detail(id);
    }

    /** Create a sale, bill or quotation. With payments in the body it's a one-step counter sale. */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> raw) {
        Body b = new Body(raw);
        // A retried or double-tapped checkout with the same key gets the first sale back.
        UUID earlier = orders.claimKey(b, "sale");
        if (earlier != null) {
            return orders.detail(earlier);
        }
        UUID id = orders.create(b);
        orders.bindKey(b, "sale", id);
        // Empties: answers wait on the lines until the sale closes; a deposit is recorded in the same transaction.
        empties.answers(id, b);
        if (takesMoney(b)) {
            empties.collect(id, b);
        }
        if (b.has("ageConfirm")) {
            // The till already asked "is the customer 18 or older?" (the sale may be saved first for an M-Pesa prompt).
            orders.confirmAge(id, new Body(b.map("ageConfirm")).bool("idChecked", false));
        }
        Map<String, Object> out = !b.list("payments").isEmpty() || b.has("discount") ? orders.pay(id, b) : orders.detail(id);
        if (b.has("offlineAt")) {
            // Rung up offline and sent when the internet came back: keep the real time of the sale.
            orders.markOffline(id, b.instant("offlineAt"));
            Map<String, Object> again = new java.util.LinkedHashMap<>(orders.detail(id));
            again.put("change", out.get("change"));
            return again;
        }
        return out;
    }

    /** Sale money, or a deposit on its own (someone leaving only that for now). */
    private static boolean takesMoney(Body b) {
        return !b.list("payments").isEmpty() || b.num("depositShown", java.math.BigDecimal.ZERO).signum() > 0;
    }

    @PostMapping("/{id}/lines")
    public Map<String, Object> addLines(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        orders.addLinesFromTill(id, new Body(raw));
        return orders.detail(id);
    }

    /** R8: the bill was printed for the customer. */
    @PostMapping("/{id}/printed")
    public Map<String, Object> printed(@PathVariable UUID id) {
        orders.printed(id);
        return Map.of("ok", true);
    }

    /** Change quantity or remove a line that hasn't gone to the kitchen yet. */
    @PatchMapping("/{id}/lines/{lineId}")
    public Map<String, Object> updateLine(@PathVariable UUID id, @PathVariable UUID lineId, @RequestBody Map<String, Object> raw) {
        orders.requireOpen(id);
        Body b = new Body(raw);
        if (raw.containsKey("staffId")) {
            // Who did the service. Commission is worked out from order_lines.staff_id (CommissionController), so this
            // fixes the credit on a saved bill. It touches no price, quantity or total, so it needs no approval.
            db.one("Line", "SELECT id FROM order_lines WHERE id = :lineId AND order_id = :id", "id", id, "lineId", lineId);
            Object sv = raw.get("staffId");
            UUID staff = null;
            if (sv != null && !sv.toString().isBlank()) {
                try {
                    staff = UUID.fromString(sv.toString().trim());
                } catch (IllegalArgumentException e) {
                    throw ApiException.bad("That staff member isn't on this business");
                }
                Long ok = db.value("SELECT count(*) FROM users WHERE id = :sid AND tenant_id = :t AND active", Long.class, "sid", staff);
                if (ok == null || ok == 0) {
                    throw ApiException.bad("That staff member isn't on this business");
                }
            }
            // A stylist may only claim a service nobody is on yet, and only for themselves: moving someone else's work
            // (and its commission) is for the till staff, a manager or the owner.
            String role = TenantContext.caller().role();
            UUID current = db.value("SELECT staff_id FROM order_lines WHERE id = :lineId AND order_id = :id", UUID.class, "lineId", lineId, "id", id);
            if ("STYLIST".equals(role)) {
                if (current != null || staff == null || !staff.equals(TenantContext.userId())) {
                    throw ApiException.forbidden("You can only put your own name on a service nobody is on yet. Ask the front desk to change it.");
                }
            }
            // Clearing the name can credit a counter sale to whoever rang it up (reports fall back to them), so only
            // the owner or a manager may take a name off. Anyone at the till may still put the right name on.
            if (staff == null && current != null && !"OWNER".equals(role) && !"MANAGER".equals(role)) {
                throw ApiException.forbidden("Only the owner or a manager can take a name off a service. Choose who did it instead.");
            }
            db.exec("UPDATE order_lines SET staff_id = :sid WHERE id = :lineId AND order_id = :id", "sid", staff, "lineId", lineId, "id", id);
            if (current != null && !current.equals(staff)) {
                // Moving work (and its commission) from one person to another leaves a trail.
                Map<String, Object> l = db.one("Line", """
                        SELECT l.name, o.number, (SELECT name FROM users WHERE id = :was) AS was, (SELECT name FROM users WHERE id = :now) AS now
                        FROM order_lines l JOIN orders o ON o.id = l.order_id WHERE l.id = :lineId""",
                        "lineId", lineId, "was", current, "now", staff);
                activity.record("STAFF_CHANGED", com.lezitech.suite.activity.ActivityLog.NOTICE,
                        l.get("name") + " on #" + l.get("number") + " moved from " + l.get("was") + " to "
                                + (l.get("now") == null ? "nobody" : l.get("now")),
                        id, null, null, null, Map.of());
            }
            if (!raw.containsKey("qty") && !raw.containsKey("discount") && !raw.containsKey("note")) {
                return orders.detail(id);
            }
        }
        orders.requireNotCatering(id, "change dishes");
        Map<String, Object> line = db.one("Line", "SELECT * FROM order_lines WHERE id = :lineId AND order_id = :id", "id", id, "lineId", lineId);
        if (!"PENDING".equals(line.get("kitchenStatus"))) {
            // A manager, or a manager's PIN at the till: the kitchen already has this dish.
            approvals.requireManager(b, "changing a dish the kitchen already has");
        }
        BigDecimal qty = b.num("qty", (BigDecimal) line.get("qty"));
        if (ByWeight.isLine(line)) {
            ByWeight.checkedQty(qty, (String) line.get("name"), (String) line.get("unitName"));
        }
        BigDecimal newDiscount = b.num("discount", (BigDecimal) line.get("discount"));
        if (newDiscount.signum() < 0) {
            throw com.lezitech.suite.common.ApiException.bad("A discount can't be below zero");
        }
        if (newDiscount.compareTo((BigDecimal) line.get("discount")) != 0) {
            approvals.require(b, "a discount");
            approvals.checkDiscountLimit(newDiscount, ((BigDecimal) line.get("unitPrice")).multiply(qty));
        }
        if (ByWeight.lineTotal(line, qty, newDiscount).signum() < 0
                || (!ByWeight.isLine(line) && ((BigDecimal) line.get("unitPrice")).multiply(qty).compareTo(newDiscount) < 0)) {
            throw com.lezitech.suite.common.ApiException.bad("The discount is bigger than the price");
        }
        // While a manager is being asked whether to cancel this bill, nothing may take value off it -- otherwise
        // the bill is worth nothing by the time they answer. Adding to it, or serving it, carries on as normal.
        boolean takingOff = qty.compareTo((BigDecimal) line.get("qty")) < 0
                || newDiscount.compareTo((BigDecimal) line.get("discount")) > 0;
        if (takingOff && "STYLIST".equals(TenantContext.caller().role()) && line.get("staffId") != null
                && !line.get("staffId").toString().equals(TenantContext.userId().toString())) {
            // Otherwise a stylist could take a colleague's service off and add it again in their own name.
            throw ApiException.forbidden("This service is in a colleague's name. Ask the front desk to change it.");
        }
        if (takingOff) {
            requests.requireNoOpenAsk(id, "taking anything off it");
            // Correcting a draft is free; once the kitchen has it or the bill is printed, a manager agrees.
            approvals.requireManagerForValueOff(id, !"PENDING".equals(line.get("kitchenStatus")), b,
                    "taking items off this bill");
        }
        // R8: taking items off after the bill was printed or the kitchen started is a warning sign.
        BigDecimal before = (BigDecimal) line.get("qty");
        BigDecimal off = before.subtract(qty.max(BigDecimal.ZERO));
        Map<String, Object> o = db.one("Order", "SELECT number, bill_printed_at FROM orders WHERE id = :id", "id", id);
        boolean printed = o.get("billPrintedAt") != null;
        boolean cooking = !"PENDING".equals(line.get("kitchenStatus"));
        String why = printed ? " after the bill was printed" : cooking ? " after the kitchen started it" : "";
        if (qty.signum() <= 0) {
            // Taking the whole line off goes through the one shared way, which writes it down.
            orders.removeLine(lineId, id, why);
        } else if (off.signum() > 0 && line.get("parentLineId") == null && line.get("dealId") == null) {
            BigDecimal value = off.multiply((BigDecimal) line.get("unitPrice"));
            activity.record("ITEM_REMOVED", printed || cooking ? com.lezitech.suite.activity.ActivityLog.CONCERN : com.lezitech.suite.activity.ActivityLog.NOTICE,
                    "Took " + off.stripTrailingZeros().toPlainString() + " × " + line.get("name") + " off #" + o.get("number")
                            + why + " (KES " + value.setScale(0, java.math.RoundingMode.HALF_UP) + ")",
                    id, line.get("itemId") == null ? null : UUID.fromString(line.get("itemId").toString()), value, null, Map.of("qty", off));
        }
        if (qty.signum() > 0) {
            db.exec("""
                    UPDATE order_lines SET qty = :qty, note = :note, discount = :discount, line_total = :total WHERE id = :lineId""",
                    "lineId", lineId, "qty", qty, "note", b.str("note", (String) line.get("note")),
                    "discount", newDiscount, "total", ByWeight.lineTotal(line, qty, newDiscount));
        }
        orders.recalc(id);
        return orders.detail(id);
    }

    @PatchMapping("/{id}")
    public Map<String, Object> update(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        orders.requireOpen(id);
        Body b = new Body(raw);
        if (b.has("customerId") || raw.containsKey("customerId")) {
            db.exec("UPDATE orders SET customer_id = :c WHERE id = :id", "id", id,
                    "c", b.has("customerId") ? UUID.fromString(b.str("customerId")) : null);
        }
        if (b.has("tableId")) {
            db.exec("UPDATE orders SET table_id = :tableId WHERE id = :id", "id", id, "tableId", UUID.fromString(b.str("tableId")));
        }
        if (b.has("guests")) {
            db.exec("UPDATE orders SET guests = :g WHERE id = :id", "id", id, "g", b.integer("guests", null));
        }
        if (b.has("note")) {
            db.exec("UPDATE orders SET note = :n WHERE id = :id", "id", id, "n", b.str("note"));
        }
        if (b.has("discount")) {
            orders.setDiscount(id, b.num("discount"), b);
        }
        return orders.detail(id);
    }

    /** Fire pending lines to the kitchen/bar screens, optionally just one course. */
    @PostMapping("/{id}/send")
    public Map<String, Object> send(@PathVariable UUID id, @RequestBody(required = false) Map<String, Object> raw) {
        orders.requireOpen(id);
        Integer course = new Body(raw).integer("course", null);
        int n = db.exec("""
                UPDATE order_lines SET kitchen_status = 'NEW', sent_at = now()
                WHERE order_id = :id AND kitchen_status = 'PENDING' AND item_id IS NOT NULL
                  AND (cast(:course as int) IS NULL OR course = cast(:course as int))
                  AND EXISTS (SELECT 1 FROM items i WHERE i.id = order_lines.item_id AND (i.kind = 'MENU' OR i.station IS NOT NULL))""",
                "id", id, "course", course);
        orders.markReadyIfDone(id);
        if (n > 0) {
            kitchenEstimates.autoEstimate(id);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>(orders.detail(id));
        out.put("sent", n);
        return out;
    }

    /**
     * The 18+ check at the till. {@code confirmed: true}: the staff member says the customer is 18 or older (optionally with
     * "ID checked"). {@code confirmed: false}: the 18+ items come off the bill (a manager's OK may be asked, as for any item taken off).
     */
    @PostMapping("/{id}/age-check")
    public Map<String, Object> ageCheck(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        Body b = new Body(raw);
        orders.requireOpen(id);
        if (b.bool("confirmed", false)) {
            orders.confirmAge(id, b.bool("idChecked", false));
        } else {
            requests.requireNoOpenAsk(id, "taking anything off it");
            orders.declineAge(id, b);
        }
        return orders.detail(id);
    }

    /** "No" on a sale that is not saved yet (still on the till): nothing to take off, but it is written down. */
    @PostMapping("/age-declined")
    public Map<String, Object> ageDeclined(@RequestBody Map<String, Object> raw) {
        if (orders.ageCheckOn()) {
            activity.record("AGE_CHECK_NO", com.lezitech.suite.activity.ActivityLog.NOTICE,
                    "Customer is under 18: took 18+ items off a sale before it was saved (" + new Body(raw).str("items", "") + ")");
        }
        return Map.of("ok", true);
    }

    @PostMapping("/{id}/pay")
    public Map<String, Object> pay(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        Body b = new Body(raw);
        if (orders.claimKey(b, "pay") != null) {
            return orders.detail(id);
        }
        orders.bindKey(b, "pay", id);
        empties.answers(id, b);
        if (takesMoney(b)) {
            empties.collect(id, b);
        }
        return orders.pay(id, b);
    }

    /** Split by item: the chosen lines move to a new bill on the same table. */
    @PostMapping("/{id}/split")
    public Map<String, Object> split(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        Map<String, Object> o = orders.requireOpen(id);
        // Moving the lines to a fresh bill would leave the asked-about one worth nothing.
        requests.requireNoOpenAsk(id, "moving items off it");

        @SuppressWarnings("unchecked")
        List<String> lineIds = (List<String>) raw.getOrDefault("lineIds", List.of());
        if (lineIds.isEmpty()) {
            throw ApiException.bad("Pick the items to move to the new bill");
        }
        Body nb = new Body(Map.of("channel", o.get("channel"), "allowSecondBill", true,
                "tableId", o.get("tableId") == null ? "" : o.get("tableId")));
        UUID newId = orders.create(nb);
        for (String lineId : lineIds) {
            db.exec("UPDATE order_lines SET order_id = :newId WHERE id = :lineId AND order_id = :id",
                    "newId", newId, "lineId", UUID.fromString(lineId), "id", id);
        }
        // The new bill inherits "the customer has seen this", so splitting is not a way to move items somewhere
        // they can be taken off for nothing. Splitting itself stays free: it is ordinary work on a busy floor.
        db.exec("""
                UPDATE orders SET bill_printed_at = coalesce(bill_printed_at, (SELECT bill_printed_at FROM orders WHERE id = :id)),
                       age_confirmed_at = (SELECT age_confirmed_at FROM orders WHERE id = :id),
                       age_confirmed_by = (SELECT age_confirmed_by FROM orders WHERE id = :id),
                       age_id_checked = (SELECT age_id_checked FROM orders WHERE id = :id)
                WHERE id = :newId""", "id", id, "newId", newId);
        orders.recalc(id);
        orders.recalc(newId);
        return orders.detail(newId);
    }

    @PostMapping("/{id}/charge-to-stay")
    public Map<String, Object> chargeToStay(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        // Moving the lines away and deleting the bill would erase an ask a manager has not answered.
        requests.requireNoOpenAsk(id, "moving it onto a room bill");
        UUID folio = orders.chargeToStay(id, UUID.fromString(new Body(raw).str("stayId")));
        return orders.detail(folio);
    }

    /** Give the money back for a completed sale. Managers only; a reason is required. */
    @PostMapping("/{id}/refund")
    public Map<String, Object> refund(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        Body b = new Body(raw);
        orders.refund(id, b.str("reason", ""), b.str("method", null));
        return orders.detail(id);
    }

    @PostMapping("/{id}/void")
    public Map<String, Object> voidOrder(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        Map<String, Object> o = db.one("Order", "SELECT status, paid FROM orders WHERE id = :id", "id", id);
        boolean hasKitchenWork = Boolean.TRUE.equals(db.value(
                "SELECT exists(SELECT 1 FROM order_lines WHERE order_id = :id AND kitchen_status <> 'PENDING')", Boolean.class, "id", id));
        if (!"OPEN".equals(o.get("status")) || hasKitchenWork) {
            TenantContext.requireRole("MANAGER");
        }
        // An empty bill can be cancelled by anybody; once anything is on it, a manager must approve --
        // unless the owner has given this job "cancel a bill without asking a manager" in Settings.
        Body body = new Body(raw);
        String approvedBy = null;
        if (everHadLines(id) && !access.mayCancelBill(TenantContext.tenantId(), TenantContext.caller().role())) {
            approvedBy = approvals.requireManager(body, "cancelling this bill");
        }
        orders.voidOrder(id, body.str("reason", "No reason given"), approvedBy);
        return orders.detail(id);
    }

    /** A member of staff who may not cancel bills asks a manager to. The bill itself is not touched. */
    @PostMapping("/{id}/ask-cancel")
    public Map<String, Object> askCancel(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        String reason = new Body(raw).str("reason", "").trim();
        if (reason.isEmpty()) {
            throw ApiException.bad("Say why this bill should be cancelled");
        }
        if (reason.length() > 200) {
            reason = reason.substring(0, 200);
        }
        Map<String, Object> o = db.one("Order", "SELECT number FROM orders WHERE id = :id", "id", id);
        String who = TenantContext.caller().name() == null ? "Staff" : TenantContext.caller().name();
        requests.raise("CANCEL_BILL", id, null, reason, who + " asks to cancel bill #" + o.get("number") + ": " + reason);
        return Map.of("asked", true, "message", "A manager has been asked. The bill stays open until they answer.");
    }

    /** Quotation accepted: it becomes an open sale/invoice ready for payment or account. */
    @PostMapping("/{id}/convert")
    public Map<String, Object> convert(@PathVariable UUID id) {
        orders.requireOpen(id);
        db.exec("UPDATE orders SET kind = 'SALE' WHERE id = :id AND kind = 'QUOTE'", "id", id);
        return orders.detail(id);
    }

    @DeleteMapping("/{id}")
    public void deleteEmpty(@PathVariable UUID id, @RequestBody(required = false) Map<String, Object> raw) {
        orders.requireOpen(id);
        requests.requireNoOpenAsk(id, "deleting it");
        if (everHadLines(id) && !access.mayCancelBill(TenantContext.tenantId(), TenantContext.caller().role())) {
            approvals.requireManager(new Body(raw == null ? Map.of() : raw), "deleting this bill");
        }
        db.exec("DELETE FROM orders WHERE id = :id AND NOT EXISTS (SELECT 1 FROM order_lines WHERE order_id = :id)", "id", id);
    }

    /** True if the bill has lines now, or ever had one taken off it (so emptying it first doesn't dodge the check). */
    private boolean everHadLines(UUID id) {
        return Boolean.TRUE.equals(db.value("SELECT exists(SELECT 1 FROM order_lines WHERE order_id = :id)", Boolean.class, "id", id))
                || Boolean.TRUE.equals(db.value("SELECT exists(SELECT 1 FROM activity_log WHERE order_id = :id AND kind = 'ITEM_REMOVED')", Boolean.class, "id", id));
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
