package com.lezitech.suite.empties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lezitech.suite.activity.ActivityLog;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Body;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.sales.CashGiven;
import com.lezitech.suite.sales.TillRules;
import com.lezitech.suite.sector.SectorCatalog;
import com.lezitech.suite.stock.StockService;
import com.lezitech.suite.tenant.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Empties and loans: cylinders and bottles. The record (container_moves) is only ever added to, and every count is a
 * sum of it: empties on hand (EMPTY) and containers with customers (CUSTOMER). Full ones are the products' own stock.
 * Deposits are the customer's money, kept apart from payments, sales, VAT, profit, balances and loyalty.
 *
 * Nothing the till says here may stop a sale: what can't be understood is left as "not asked".
 */
@Component
public class Empties {

    private final Db db;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SectorCatalog sectors;
    private final TillRules tills;
    private final ActivityLog activity;
    private final StockService stock;
    private final CashGiven cashGiven;

    /**
     * The most a gas cylinder's deposit may be, by size in kg (Legal Notice 189 of 2025, Sixth Schedule), and what a
     * new size starts with. The one place this table is kept; the web app is told each container's limit.
     */
    private static final Map<String, BigDecimal> CYLINDER_DEPOSIT_LIMITS = Map.of(
            "0.5", new BigDecimal("200"), "1", new BigDecimal("400"), "3", new BigDecimal("900"),
            "6", new BigDecimal("1500"), "13", new BigDecimal("2000"));

    public Empties(Db db, JdbcTemplate jdbc, ObjectMapper json, SectorCatalog sectors, TillRules tills, ActivityLog activity, StockService stock,
                   CashGiven cashGiven) {
        this.cashGiven = cashGiven;
        this.activity = activity;
        this.stock = stock;
        this.db = db;
        this.jdbc = jdbc;
        this.json = json;
        this.sectors = sectors;
        this.tills = tills;
    }

    /** On for refill shops; any other business can switch it on in Settings (and a refill shop can switch it off). */
    public boolean enabled() {
        Map<String, Object> t = jdbc.queryForMap("SELECT sector, sub_sector, settings::text AS s FROM tenants WHERE id = ?", TenantContext.tenantId());
        try {
            JsonNode v = json.readTree((String) t.get("s")).path("features").path("empties");
            if (v.isBoolean()) {
                return v.asBoolean();
            }
        } catch (Exception ignored) {
            // fall back to the sub-sector default
        }
        return sectors.get((String) t.get("sector"), (String) t.get("sub_sector")).path("features").path("empties").asBoolean(false);
    }

    /** Null for sizes, bottles and jerrycans that have no limit. */
    public static BigDecimal depositLimit(String kind, BigDecimal size, String unit) {
        return "CYLINDER".equals(kind) && "kg".equals(unit) ? CYLINDER_DEPOSIT_LIMITS.get(size.stripTrailingZeros().toPlainString()) : null;
    }

    static String overLimit(String size, BigDecimal limit) {
        return "The most a " + size + " cylinder deposit can be is KES " + String.format("%,d", limit.longValue()) + " (EPRA rule)";
    }

    /** Off unless the owner says the brand owners have agreed. */
    public boolean otherBrands() {
        String s = jdbc.queryForObject("SELECT settings #>> '{features,otherBrandEmpties}' FROM tenants WHERE id = ?", String.class, TenantContext.tenantId());
        return "true".equals(s);
    }

    /** Both named a brand and they differ (cylinders only; an unbranded record accepts any). */
    boolean otherBrand(UUID own, UUID brought) {
        return db.value("""
                SELECT count(*) FROM container_types a JOIN container_types b ON a.id = :a AND b.id = :b
                WHERE a.kind = 'CYLINDER' AND a.brand <> '' AND b.brand <> '' AND lower(a.brand) <> lower(b.brand)""",
                Long.class, "a", own, "b", brought) > 0;
    }

    /** Where the caller is working: their branch, else the main place. */
    UUID here() {
        return stock.defaultLocation();
    }

    // ---------------- the sale ----------------

    /**
     * What the till was told, sent beside a sale or its payment:
     * {customer:{id | name, phone}, lines:[{itemId, brought, lent, serial}], deposits:[{containerId, amount, method, reference}]}.
     * "brought" is a number (the product's own container) or [{containerId, qty}] when the empties are other brands.
     * Only the same kind and size counts; anything else is left unanswered.
     * Everything waits on the order lines until the sale is paid or closed; only then is a deposit booked.
     */
    public void answers(UUID orderId, Body sale) {
        if (!(sale.raw("empties") instanceof Map<?, ?>)) {
            return;
        }
        Body e = new Body(sale.map("empties"));
        Map<String, Object> order = db.find("SELECT status, kind FROM orders WHERE id = :id FOR UPDATE", "id", orderId).orElse(null);
        if (order == null || !"OPEN".equals(order.get("status")) || "QUOTE".equals(order.get("kind"))) {
            return;
        }
        boolean offline = sale.has("offlineAt");
        UUID customer = customer(e.raw("customer"));
        // Lines lent by this answer: only these take a deposit now. An earlier line keeps its answer and its deposit.
        java.util.Set<Object> now = new java.util.HashSet<>();
        for (Body a : bodies(e.raw("lines"))) {
            UUID item = uuid(a.raw("itemId"));
            if (item == null) {
                continue;
            }
            UUID own = db.find("SELECT container_id FROM items WHERE id = :i AND container_mode = 'SWAP'", "i", item)
                    .map(r -> uuid(r.get("containerId"))).orElse(null);
            if (own == null) {
                continue;
            }
            Map<UUID, BigDecimal> brought = new LinkedHashMap<>();
            if (a.raw("brought") instanceof List<?>) {
                for (Body x : bodies(a.raw("brought"))) {
                    UUID as = uuid(x.raw("containerId"));
                    if (as != null && sameSize(own, as)) {
                        brought.merge(as, count(x.raw("qty")), BigDecimal::add);
                    }
                }
            } else {
                brought.put(own, count(a.raw("brought")));
            }
            // Lending without knowing who to is not a loan anyone can follow up: leave it "not asked".
            BigDecimal lent = customer == null ? BigDecimal.ZERO : count(a.raw("lent"));
            String serial = serial(a.raw("serial"));
            UUID only = uuid(a.raw("lineId"));
            for (Map<String, Object> l : db.list("""
                    SELECT id, qty * coalesce(pack_size, 1) AS qty, empties_lent FROM order_lines
                    WHERE order_id = :o AND item_id = :i AND (cast(:l as uuid) IS NULL OR id = cast(:l as uuid))
                    ORDER BY created_at, id""", "o", orderId, "i", item, "l", only)) {
                if (l.get("emptiesLent") != null) {
                    continue;
                }
                BigDecimal room = ((BigDecimal) l.get("qty")).max(BigDecimal.ZERO);
                List<Map<String, Object>> took = new ArrayList<>();
                for (Map.Entry<UUID, BigDecimal> x : brought.entrySet()) {
                    BigDecimal n = x.getValue().min(room);
                    if (n.signum() > 0) {
                        took.add(Map.of("id", x.getKey().toString(), "qty", n));
                        x.setValue(x.getValue().subtract(n));
                        room = room.subtract(n);
                        // The sale is never refused for this: what is in the shop is written down, and noted.
                        if (!otherBrands() && otherBrand(own, x.getKey())) {
                            activity.record("EMPTIES_OTHER_BRAND", ActivityLog.NOTICE, "Took another brand's empty cylinder though the shop does not accept them",
                                    orderId, null, null, null, Map.of("container", x.getKey().toString()));
                        }
                    }
                }
                BigDecimal x = lent.min(room);
                lent = lent.subtract(x);
                if (took.isEmpty() && x.signum() == 0) {
                    continue;
                }
                db.exec("""
                        UPDATE order_lines SET empties_brought = cast(:b as jsonb), empties_lent = :x, empties_customer_id = :c,
                               empties_serial = :serial WHERE id = :id""",
                        "id", l.get("id"), "b", db.toJson(took), "x", x, "c", x.signum() > 0 ? customer : null,
                        "serial", x.signum() > 0 ? serial : null);
                if (x.signum() > 0) {
                    now.add(l.get("id"));
                }
            }
        }
        holdDeposits(orderId, e, offline, !sale.list("payments").isEmpty(), now);
    }

    /** A deposit goes on the lent line of its container and waits there for the sale to be paid or closed. */
    private void holdDeposits(UUID orderId, Body e, boolean offline, boolean paying, java.util.Set<Object> now) {
        // One entry per container and way of paying: cash and M-Pesa are never added together.
        Map<String, BigDecimal> wanted = new LinkedHashMap<>();
        Map<String, Body> how = new LinkedHashMap<>();
        Map<UUID, BigDecimal> perContainer = new LinkedHashMap<>();
        for (Body d : bodies(e.raw("deposits"))) {
            BigDecimal amount = money(d.raw("amount"));
            UUID container = uuid(d.raw("containerId"));
            if (amount.signum() > 0 && container != null) {
                String key = container + " " + ("MPESA".equalsIgnoreCase(String.valueOf(d.raw("method"))) ? "MPESA" : "CASH");
                wanted.merge(key, amount, BigDecimal::add);
                how.put(key, d);
                perContainer.merge(container, amount, BigDecimal::add);
            }
        }
        Map<UUID, List<Map<String, Object>>> lines = new LinkedHashMap<>();
        for (Map.Entry<UUID, BigDecimal> w : perContainer.entrySet()) {
            List<Map<String, Object>> lent = db.list("""
                    SELECT l.id, l.empties_lent, t.kind, t.size, t.unit FROM order_lines l JOIN items i ON i.id = l.item_id
                    JOIN container_types t ON t.id = i.container_id
                    WHERE l.order_id = :o AND i.container_id = :c AND l.empties_lent > 0 ORDER BY l.created_at, l.id""",
                    "o", orderId, "c", w.getKey()).stream().filter(l -> now.contains(l.get("id"))).toList();
            if (lent.isEmpty()) {
                continue;
            }
            BigDecimal count = lent.stream().map(l -> (BigDecimal) l.get("emptiesLent")).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal size = (BigDecimal) lent.get(0).get("size");
            BigDecimal limit = depositLimit((String) lent.get(0).get("kind"), size, (String) lent.get(0).get("unit"));
            if (limit != null && w.getValue().compareTo(limit.multiply(count)) > 0) {
                String said = overLimit(plain(size) + "kg", limit);
                if (!offline) {
                    throw ApiException.bad(said);
                }
                // The money is already in the drawer: keep the sale and say so.
                activity.record("EMPTIES_OVER_LIMIT", ActivityLog.CONCERN, "A sale made without internet took KES " + plain(w.getValue())
                        + " deposit. " + said, orderId, null, w.getValue(), null, Map.of("container", w.getKey().toString()));
            }
            lines.put(w.getKey(), new java.util.ArrayList<>(lent));
        }
        for (Map.Entry<String, BigDecimal> w : wanted.entrySet()) {
            UUID container = UUID.fromString(w.getKey().substring(0, 36));
            String method = w.getKey().substring(37);
            List<Map<String, Object>> free = lines.get(container);
            if (free == null) {
                continue;
            }
            // Each way of paying sits on its own lent line.
            if (free.isEmpty()) {
                throw ApiException.bad("Take the whole deposit for that cylinder or bottle one way: cash or M-Pesa");
            }
            // Cash has to land in somebody's till count.
            if ("CASH".equals(method) && paying && !offline) {
                tills.requireOpenTill();
            }
            Body d = how.get(w.getKey());
            String ref = d.raw("reference") == null ? null : clip(String.valueOf(d.raw("reference")).trim(), 60);
            db.exec("UPDATE order_lines SET empties_deposit = :a, empties_deposit_method = :m, empties_deposit_ref = :r WHERE id = :id",
                    "id", free.remove(0).get("id"), "a", w.getValue(), "m", method, "r", ref == null || ref.isEmpty() ? null : ref);
        }
    }

    static String clip(String s, int n) {
        return s == null || s.length() <= n ? s : s.substring(0, n);
    }

    static String serial(Object o) {
        String s = o == null ? "" : String.valueOf(o).trim().toUpperCase();
        return s.isEmpty() ? null : clip(s, 60);
    }

    /** One line in the deposit record, in the current person's till if they have one open (else the given one). */
    private void deposit(UUID container, UUID customer, UUID order, UUID orderLine, String kind, BigDecimal amount, String method,
                         String reference, UUID location, UUID from, String serial, String returnedBy, String reason, UUID otherwiseShift) {
        if ("MPESA".equals(method)) {
            cashGiven.lockCodes(java.util.Collections.singletonList(reference));
        }
        UUID shift = db.value("SELECT id FROM shifts WHERE user_id = :u AND status = 'OPEN' LIMIT 1", UUID.class);
        db.exec("""
                INSERT INTO container_deposits (tenant_id, container_id, customer_id, order_id, order_line_id, kind, amount, method,
                        reference, location_id, from_location_id, serial, returned_by, reason, shift_id, user_id, user_name)
                VALUES (:t, :c, :cust, :o, :line, :k, :a, :m, :ref, :loc, :from, :serial, :by, :why, :shift, :u, :name)
                ON CONFLICT DO NOTHING""",
                "c", container, "cust", customer, "o", order, "line", orderLine, "k", kind, "a", amount, "m", method, "ref", reference,
                "loc", location, "from", from, "serial", serial, "by", returnedBy, "why", reason,
                "shift", "KEPT".equals(kind) ? null : shift != null ? shift : otherwiseShift, "name", who());
    }

    void move(UUID container, String place, BigDecimal qty, String reason, UUID customer, UUID order, BigDecimal worth, String note,
              UUID location, UUID from, String serial, String returnedBy) {
        // A serial number belongs to one cylinder, not to every one lent with it.
        if (serial != null && "CUSTOMER".equals(place) && qty.compareTo(BigDecimal.ONE) > 0) {
            move(container, place, BigDecimal.ONE, reason, customer, order, worth, note, location, from, serial, returnedBy);
            move(container, place, qty.subtract(BigDecimal.ONE), reason, customer, order, null, note, location, from, null, returnedBy);
            return;
        }
        db.exec("""
                INSERT INTO container_moves (tenant_id, container_id, place, qty, reason, customer_id, order_id, worth, note,
                                             location_id, from_location_id, serial, returned_by, user_id, user_name)
                VALUES (:t, :c, :place, :qty, :reason, :cust, :o, :worth, :note, :loc, :from, :serial, :by, :u, :name)""",
                "c", container, "place", place, "qty", qty, "reason", reason, "cust", customer, "o", order, "worth", worth,
                "note", note == null ? null : clip(note, 300), "loc", location, "from", from, "serial", serial,
                "by", returnedBy == null ? null : clip(returnedBy, 120), "name", who());
    }

    private static String who() {
        TenantContext.Caller c = TenantContext.callerOrNull();
        return c == null ? null : c.name();
    }

    // ---------------- deposits still to be collected ----------------

    /** Lines with a deposit typed on them: what was typed, cut to what is on the line now, and nothing once booked. */
    private List<Map<String, Object>> waiting(UUID orderId) {
        List<Map<String, Object>> lines = db.list("""
                SELECT l.id, i.container_id, l.qty * coalesce(l.pack_size, 1) AS qty, l.empties_lent, l.empties_customer_id,
                       l.empties_serial, l.empties_deposit, l.empties_deposit_method, l.empties_deposit_ref,
                       EXISTS (SELECT 1 FROM container_deposits k WHERE k.order_line_id = l.id AND k.kind = 'TAKEN') AS booked
                FROM order_lines l JOIN items i ON i.id = l.item_id
                WHERE l.order_id = :o AND i.container_mode = 'SWAP' AND i.container_id IS NOT NULL AND l.empties_deposit > 0""",
                "o", orderId);
        lines.removeIf(l -> Boolean.TRUE.equals(l.get("booked")) || cut(l).signum() <= 0);
        return lines;
    }

    /** The deposit for a line, cut down if fewer are on it than were lent when it was typed. */
    private static BigDecimal cut(Map<String, Object> l) {
        BigDecimal asked = nz(l.get("emptiesLent"));
        BigDecimal lent = asked.min(((BigDecimal) l.get("qty")).max(BigDecimal.ZERO));
        BigDecimal amount = nz(l.get("emptiesDeposit"));
        return lent.compareTo(asked) < 0 ? amount.multiply(lent).divide(asked, 2, RoundingMode.HALF_UP) : amount;
    }

    /** What the till must still collect on this order, in cash and by M-Pesa, and for which line. */
    public Map<String, Object> depositToCollect(UUID orderId) {
        BigDecimal cash = BigDecimal.ZERO;
        BigDecimal mpesa = BigDecimal.ZERO;
        Map<String, BigDecimal> lines = new LinkedHashMap<>();
        for (Map<String, Object> l : waiting(orderId)) {
            if ("MPESA".equals(l.get("emptiesDepositMethod"))) {
                mpesa = mpesa.add(cut(l));
            } else {
                cash = cash.add(cut(l));
            }
            lines.put(String.valueOf(l.get("id")), cut(l));
        }
        return Map.of("cash", cash, "mpesa", mpesa, "lines", lines);
    }

    /**
     * The till is taking money for this order: the deposits waiting on its lines are booked now, once. The page says what
     * deposit it showed; a different figure here stops the payment, unless the sale already happened without internet.
     */
    public void collect(UUID orderId, Body payment) {
        Map<String, Object> order = db.find("SELECT status, kind, location_id FROM orders WHERE id = :id FOR UPDATE", "id", orderId).orElse(null);
        if (order == null || !"OPEN".equals(order.get("status")) || "QUOTE".equals(order.get("kind"))) {
            return;
        }
        // Deposit codes and the sale's codes together, before either is written.
        cashGiven.lockCodes(orderId, payment.list("payments"));
        List<Map<String, Object>> waiting = waiting(orderId);
        if (payment.has("depositShown")) {
            BigDecimal mine = waiting.stream().map(Empties::cut).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (mine.compareTo(money(payment.raw("depositShown"))) != 0) {
                String said = "The deposit changed to KES " + String.format("%,d", mine.setScale(0, RoundingMode.HALF_UP).longValue());
                if (!payment.has("offlineAt")) {
                    throw ApiException.conflict(said + ". Check the total and take payment again");
                }
                activity.record("EMPTIES_DEPOSIT_CHANGED", ActivityLog.CONCERN, "A sale made without internet showed a deposit of KES "
                        + plain(money(payment.raw("depositShown"))) + ". " + said, orderId, null, mine, null, Map.of());
            }
        }
        // A deposit paid on its own still has to land in somebody's till count.
        if (!payment.has("offlineAt") && waiting.stream().anyMatch(l -> !"MPESA".equals(l.get("emptiesDepositMethod")))) {
            tills.requireOpenTill();
        }
        UUID place = order.get("locationId") == null ? stock.defaultLocation() : uuid(order.get("locationId"));
        for (Map<String, Object> l : waiting) {
            take(orderId, l, cut(l), place, null);
        }
    }

    private void take(UUID orderId, Map<String, Object> l, BigDecimal amount, UUID place, UUID sellersShift) {
        deposit(uuid(l.get("containerId")), uuid(l.get("emptiesCustomerId")), orderId, uuid(l.get("id")), "TAKEN", amount,
                (String) l.get("emptiesDepositMethod"), (String) l.get("emptiesDepositRef"), place, null,
                (String) l.get("emptiesSerial"), null, null, sellersShift);
    }

    /** The sale is closing (paid or on account): move what was answered, note the rest as not asked, book the deposits. */
    public void closed(UUID orderId) {
        boolean on = enabled();
        Map<String, Object> order = db.one("Order", "SELECT location_id, user_id FROM orders WHERE id = :id", "id", orderId);
        UUID place = order.get("locationId") == null ? stock.defaultLocation() : uuid(order.get("locationId"));
        // Deposits go where the sale's cash goes: the till of whoever takes it. Only when nobody is signed in (an M-Pesa
        // prompt closes the sale) is it the seller's open till.
        TenantContext.Caller caller = TenantContext.callerOrNull();
        UUID otherwise = caller != null && caller.userId() != null ? null
                : db.value("SELECT id FROM shifts WHERE user_id = :w AND status = 'OPEN' LIMIT 1", UUID.class, "w", uuid(order.get("userId")));
        for (Map<String, Object> l : db.list("""
                SELECT l.id, i.container_id, l.qty * coalesce(l.pack_size, 1) AS qty, l.empties_brought::text AS brought,
                       l.empties_lent, l.empties_customer_id, l.empties_serial, l.empties_deposit, l.empties_deposit_method,
                       l.empties_deposit_ref
                FROM order_lines l JOIN items i ON i.id = l.item_id
                WHERE l.order_id = :o AND i.container_mode = 'SWAP' AND i.container_id IS NOT NULL""", "o", orderId)) {
            boolean answered = l.get("emptiesLent") != null;
            if (!on && !answered) {
                continue;
            }
            UUID container = uuid(l.get("containerId"));
            BigDecimal qty = ((BigDecimal) l.get("qty")).max(BigDecimal.ZERO);
            // The quantity may have been lowered after the question was answered.
            BigDecimal asked = nz(l.get("emptiesLent"));
            BigDecimal lent = asked.min(qty);
            BigDecimal rest = qty.subtract(lent);
            for (JsonNode x : read((String) l.get("brought"))) {
                UUID as = uuid(x.path("id").asText());
                BigDecimal n = x.path("qty").decimalValue().min(rest);
                if (n.signum() > 0 && as != null && sameSize(container, as)) {
                    move(as, "EMPTY", n, "SALE_BROUGHT", null, orderId, null, null, place, null, null, null);
                    rest = rest.subtract(n);
                }
            }
            if (lent.signum() > 0) {
                UUID customer = uuid(l.get("emptiesCustomerId"));
                String serial = (String) l.get("emptiesSerial");
                move(container, "CUSTOMER", lent, "SALE_LENT", customer, orderId, null, null, place, null, serial, null);
                BigDecimal amount = cut(l);
                if (amount.signum() > 0) {
                    take(orderId, l, amount, place, otherwise);
                }
            }
            if (rest.signum() > 0) {
                move(container, "NONE", rest, "NOT_ASKED", null, orderId, null, null, place, null, null, null);
            }
        }
    }

    private JsonNode read(String text) {
        try {
            return text == null ? json.createArrayNode() : json.readTree(text);
        } catch (Exception e) {
            return json.createArrayNode();
        }
    }

    /** An empty can stand in for another only when it is the same kind and size; the brand may differ. */
    boolean sameSize(UUID one, UUID other) {
        return db.value("""
                SELECT count(*) FROM container_types a JOIN container_types b ON a.kind = b.kind AND a.size = b.size AND a.unit = b.unit
                WHERE a.id = :a AND b.id = :b""", Long.class, "a", one, "b", other) > 0;
    }

    /** "K-Gas 6kg cylinder", "20L bottle". */
    public static String nameOf(String kind, BigDecimal size, String unit, String brand) {
        String n = size.stripTrailingZeros().toPlainString() + unit + " " + kind.toLowerCase();
        return brand == null || brand.isBlank() ? n : brand.trim() + " " + n;
    }

    /** The container of this kind, size and brand, made if the business has none yet. */
    public UUID type(String kind, BigDecimal size, String unit, String brand, BigDecimal worth, BigDecimal deposit) {
        String b = brand == null ? "" : brand.trim();
        UUID found = db.value("SELECT id FROM container_types WHERE kind = :k AND size = :s AND unit = :u2 AND lower(brand) = lower(:b)",
                UUID.class, "k", kind, "s", size, "u2", unit, "b", b);
        return found != null ? found : db.insert("""
                INSERT INTO container_types (tenant_id, kind, size, unit, brand, name, worth, deposit)
                VALUES (:t, :k, :s, :u2, :b, :n, :w, :d) RETURNING id""",
                "k", kind, "s", size, "u2", unit, "b", b, "n", nameOf(kind, size, unit, b), "w", worth,
                "d", deposit != null ? deposit : depositLimit(kind, size, unit) != null ? depositLimit(kind, size, unit) : BigDecimal.ZERO);
    }

    /**
     * A refunded sale: the moves it made are undone. A lent container still out comes off the customer; one already
     * brought back is in the empties, and goes out of them again; a lost one is neither.
     */
    public void refunded(UUID orderId) {
        for (Map<String, Object> m : db.list("""
                SELECT container_id, customer_id, reason, location_id, sum(qty) AS qty, min(created_at) AS at FROM container_moves
                WHERE order_id = :o AND reason IN ('SALE_BROUGHT', 'SALE_LENT')
                GROUP BY container_id, customer_id, reason, location_id""", "o", orderId)) {
            UUID container = uuid(m.get("containerId"));
            UUID customer = uuid(m.get("customerId"));
            UUID place = uuid(m.get("locationId"));
            BigDecimal qty = (BigDecimal) m.get("qty");
            if ("SALE_BROUGHT".equals(m.get("reason"))) {
                move(container, "EMPTY", qty.negate(), "REVERSED", null, orderId, null, null, place, null, null, null);
                continue;
            }
            if (customer == null) {
                continue;
            }
            lock(customer);
            // Returns are not tied to a sale, so they count against the oldest loan first: what is still out from this
            // sale is what the customer holds beyond everything lent to them after it.
            BigDecimal newer = db.value("""
                    SELECT coalesce(sum(n.qty), 0) FROM container_moves n
                    WHERE n.container_id = :c AND n.customer_id = :cust AND n.place = 'CUSTOMER' AND n.order_id IS DISTINCT FROM :o
                      AND n.created_at > (SELECT max(created_at) FROM container_moves WHERE order_id = :o AND container_id = :c AND reason = 'SALE_LENT')
                      AND (n.qty > 0 OR (n.reason = 'REVERSED' AND EXISTS (SELECT 1 FROM container_moves l
                            WHERE l.order_id = n.order_id AND l.container_id = :c AND l.reason = 'SALE_LENT'
                              AND l.created_at > (SELECT max(created_at) FROM container_moves WHERE order_id = :o AND container_id = :c AND reason = 'SALE_LENT'))))""",
                    BigDecimal.class, "c", container, "cust", customer, "o", orderId);
            BigDecimal out = held(container, customer).subtract(newer.max(BigDecimal.ZERO)).max(BigDecimal.ZERO).min(qty);
            if (out.signum() > 0) {
                move(container, "CUSTOMER", out.negate(), "REVERSED", customer, orderId, null, null, place, null, null, null);
            }
            BigDecimal back = db.value("""
                    SELECT coalesce(-sum(r.qty), 0) FROM container_moves r
                    WHERE r.container_id = :c AND r.customer_id = :cust AND r.place = 'CUSTOMER' AND r.reason = 'RETURNED'
                      AND r.created_at >= (SELECT min(created_at) FROM container_moves WHERE order_id = :o AND container_id = :c)""",
                    BigDecimal.class, "c", container, "cust", customer, "o", orderId);
            BigDecimal remove = qty.subtract(out).min(back.max(BigDecimal.ZERO));
            if (remove.signum() > 0) {
                // Off the branch that took them back, which may not be the one that sold.
                for (Map<String, Object> r : db.list("""
                        SELECT container_id, location_id, sum(qty) AS qty FROM container_moves
                        WHERE customer_id = :cust AND place = 'EMPTY' AND reason IN ('RETURNED', 'REVERSED')
                          AND from_location_id = cast(:from as uuid)
                        GROUP BY container_id, location_id HAVING sum(qty) > 0 ORDER BY max(created_at) DESC""",
                        "cust", customer, "from", place)) {
                    UUID as = uuid(r.get("containerId"));
                    BigDecimal n = remove.min((BigDecimal) r.get("qty"));
                    if (n.signum() > 0 && sameSize(container, as)) {
                        move(as, "EMPTY", n.negate(), "REVERSED", customer, orderId, null, null, uuid(r.get("locationId")), place, null, null);
                        remove = remove.subtract(n);
                    }
                }
            }
        }
    }

    /** A bill cancelled before it was paid: nothing was booked, and anything that somehow was goes straight back. */
    public void cancelled(UUID orderId) {
        for (Map<String, Object> d : db.list("""
                SELECT container_id, customer_id, method, sum(amount) AS amount FROM container_deposits
                WHERE order_id = :o GROUP BY container_id, customer_id, method HAVING sum(amount) > 0""", "o", orderId)) {
            giveBack(uuid(d.get("containerId")), uuid(d.get("customerId")), orderId, (BigDecimal) d.get("amount"), "BACK",
                    (String) d.get("method"), null, here(), null, null, "Sale cancelled");
        }
    }

    /** A sale rung up offline keeps its real time here too. */
    public void markOffline(UUID orderId, Instant at) {
        Timestamp ts = Timestamp.from(at);
        db.exec("UPDATE container_moves SET created_at = :at WHERE order_id = :id", "id", orderId, "at", ts);
        db.exec("UPDATE container_deposits SET created_at = :at WHERE order_id = :id", "id", orderId, "at", ts);
    }

    public BigDecimal depositHeld(UUID orderId) {
        return db.value("SELECT coalesce(sum(amount), 0) FROM container_deposits WHERE order_id = :o", BigDecimal.class, "o", orderId);
    }

    // ---------------- money going back ----------------

    /** The customer's row is held while what they have is checked, so two tills can't pay or take back the same twice. */
    void lock(UUID customer) {
        db.one("Customer", "SELECT id FROM customers WHERE id = :id FOR UPDATE", "id", customer);
    }

    /**
     * What is still held for this customer and container, cash and M-Pesa together. A deposit on a bill still open
     * belongs to that bill: it counts only when the bill itself is named.
     */
    BigDecimal netDeposit(UUID container, UUID customer) {
        return netDeposit(container, customer, null);
    }

    private BigDecimal netDeposit(UUID container, UUID customer, UUID order) {
        return db.value("""
                SELECT coalesce(sum(k.amount), 0) FROM container_deposits k LEFT JOIN orders o ON o.id = k.order_id
                WHERE k.container_id = :c AND k.customer_id = :cust
                  AND CASE WHEN cast(:o as uuid) IS NULL THEN o.status IS DISTINCT FROM 'OPEN' ELSE k.order_id = cast(:o as uuid) END""",
                BigDecimal.class, "c", container, "cust", customer, "o", order).max(BigDecimal.ZERO);
    }

    /**
     * Deposit booked on an open bill for more than its lines now hold (a quantity lowered, a line taken off): by
     * container, customer and the way it was paid.
     */
    private List<Map<String, Object>> extra(UUID orderId) {
        Map<String, Map<String, Object>> by = new LinkedHashMap<>();
        for (Map<String, Object> k : db.list("""
                SELECT k.container_id, k.customer_id, k.method, k.kind, k.amount, l.id AS line_id, l.empties_lent, l.empties_deposit,
                       l.qty * coalesce(l.pack_size, 1) AS qty
                FROM container_deposits k JOIN orders o ON o.id = k.order_id LEFT JOIN order_lines l ON l.id = k.order_line_id
                WHERE k.order_id = :o AND o.status = 'OPEN' AND k.method <> 'NONE' AND k.customer_id IS NOT NULL""", "o", orderId)) {
            Map<String, Object> sum = by.computeIfAbsent(k.get("containerId") + " " + k.get("customerId") + " " + k.get("method"), x -> {
                Map<String, Object> m = new LinkedHashMap<>(k);
                m.put("amount", BigDecimal.ZERO);
                return m;
            });
            BigDecimal amount = (BigDecimal) k.get("amount");
            if ("TAKEN".equals(k.get("kind")) && k.get("lineId") != null) {
                amount = amount.subtract(amount.min(cut(k)));
            }
            sum.put("amount", ((BigDecimal) sum.get("amount")).add(amount));
        }
        return by.values().stream().filter(m -> ((BigDecimal) m.get("amount")).signum() > 0).toList();
    }

    public BigDecimal depositToGiveBack(UUID orderId) {
        return extra(orderId).stream().map(m -> (BigDecimal) m.get("amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Gives back just the extra, each part the way it came in. Returns what went. */
    BigDecimal giveBackExtra(UUID orderId) {
        BigDecimal went = BigDecimal.ZERO;
        for (Map<String, Object> m : extra(orderId)) {
            String method = (String) m.get("method");
            if ("CASH".equals(method)) {
                tills.requireOpenTill();
            }
            went = went.add(giveBack(uuid(m.get("containerId")), uuid(m.get("customerId")), orderId, (BigDecimal) m.get("amount"),
                    "BACK", method, null, here(), null, null, "the bill now has fewer lent"));
        }
        return went;
    }

    /**
     * The only way a deposit leaves: never more than is still held, taken off the sales it came from (oldest first),
     * and written in the Activity log. {@code order} limits it to one sale. Returns what actually went.
     */
    BigDecimal giveBack(UUID container, UUID customer, UUID order, BigDecimal amount, String kind, String method, String reference,
                        UUID place, String serial, String returnedBy, String reason) {
        if (customer == null || container == null) {
            return BigDecimal.ZERO;
        }
        lock(customer);
        BigDecimal left = amount.min(netDeposit(container, customer, order));
        BigDecimal went = BigDecimal.ZERO;
        for (Map<String, Object> r : db.list("""
                SELECT order_id, sum(amount) AS amount, (array_agg(location_id ORDER BY created_at))[1] AS location_id
                FROM container_deposits WHERE container_id = :c AND customer_id = :cust
                  AND CASE WHEN cast(:o as uuid) IS NULL
                           THEN NOT EXISTS (SELECT 1 FROM orders x WHERE x.id = container_deposits.order_id AND x.status = 'OPEN')
                           ELSE order_id = cast(:o as uuid) END
                GROUP BY order_id HAVING sum(amount) > 0 ORDER BY min(created_at)""", "c", container, "cust", customer, "o", order)) {
            BigDecimal part = left.min((BigDecimal) r.get("amount"));
            if (part.signum() <= 0) {
                break;
            }
            deposit(container, customer, uuid(r.get("orderId")), null, kind, part.negate(), method, reference, place,
                    uuid(r.get("locationId")), serial, returnedBy, reason, null);
            left = left.subtract(part);
            went = went.add(part);
        }
        if (went.signum() > 0 && !"KEPT".equals(kind)) {
            Map<String, Object> w = db.one("Customer", """
                    SELECT (SELECT name FROM customers WHERE id = :cust) AS name,
                           (SELECT name FROM container_types WHERE id = :c) AS container""", "cust", customer, "c", container);
            activity.record("EMPTIES_DEPOSIT_BACK", reason != null && returnedBy == null ? ActivityLog.CONCERN : ActivityLog.NOTICE,
                    who() + " gave back a KES " + plain(went) + " deposit (" + method + ") to " + w.get("name") + " for "
                            + w.get("container") + (serial == null ? "" : ", serial " + serial)
                            + (returnedBy == null ? "" : ", brought by " + returnedBy) + (reason == null ? "" : ": " + reason),
                    order, null, went, null, Map.of("container", container.toString(), "customer", customer.toString()));
        }
        return went;
    }

    // ---------------- counts ----------------

    BigDecimal held(UUID container, UUID customer) {
        return db.value("SELECT coalesce(sum(qty), 0) FROM container_moves WHERE container_id = :c AND customer_id = :cust AND place = 'CUSTOMER'",
                BigDecimal.class, "c", container, "cust", customer);
    }

    /** One batch still with a customer. */
    static final class Out {
        BigDecimal qty;
        final String serial;
        final UUID place;
        final Object since;

        Out(BigDecimal qty, String serial, UUID place, Object since) {
            this.qty = qty;
            this.serial = serial;
            this.place = place;
            this.since = since;
        }
    }

    /**
     * What one customer still has of one container, from its CUSTOMER moves in time order: what went back comes off
     * the batch with the same serial number, else off the oldest.
     */
    static List<Out> outstanding(List<Map<String, Object>> moves) {
        List<Out> out = new ArrayList<>();
        BigDecimal owedBack = BigDecimal.ZERO;
        for (Map<String, Object> m : moves) {
            BigDecimal q = (BigDecimal) m.get("qty");
            String serial = (String) m.get("serial");
            if (q.signum() > 0) {
                out.add(new Out(q, serial, uuid(m.get("locationId")), m.get("createdAt")));
                continue;
            }
            BigDecimal back = q.negate();
            for (int pass = 0; pass < 2 && back.signum() > 0; pass++) {
                for (Out o : out) {
                    if (back.signum() > 0 && o.qty.signum() > 0 && (pass == 1 || (serial != null && serial.equals(o.serial)))) {
                        BigDecimal n = back.min(o.qty);
                        o.qty = o.qty.subtract(n);
                        back = back.subtract(n);
                    }
                }
            }
            owedBack = owedBack.add(back);
        }
        out.removeIf(o -> o.qty.signum() <= 0);
        return out;
    }

    // ---------------- the night summary ----------------

    /** What went missing that day (lost by a customer, or short on a count), with its worth; null when nothing did. */
    public Map<String, Object> nightLine(LocalDate day) {
        if (!enabled()) {
            return null;
        }
        ZoneId nairobi = ZoneId.of("Africa/Nairobi");
        Map<String, Object> r = db.one("Empties", """
                SELECT coalesce(sum(-qty), 0) AS missing, coalesce(sum(worth), 0) AS value FROM container_moves
                WHERE ((reason = 'LOST') OR (reason = 'COUNT' AND qty < 0)) AND created_at >= :from AND created_at < :to""",
                "from", Timestamp.from(day.atStartOfDay(nairobi).toInstant()), "to", Timestamp.from(day.plusDays(1).atStartOfDay(nairobi).toInstant()));
        BigDecimal missing = (BigDecimal) r.get("missing");
        if (missing.signum() == 0) {
            return null;
        }
        BigDecimal value = (BigDecimal) r.get("value");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("missing", missing.stripTrailingZeros());
        out.put("value", value);
        out.put("text", "Cylinders and bottles: " + plain(missing) + " missing, worth KES " + plain(value));
        return out;
    }

    static String plain(BigDecimal n) {
        return n.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    // ---------------- reading what was sent ----------------

    /** An existing customer by id or phone, or a new one from a name and phone; null when there is not enough to know who. */
    UUID customer(Object sent) {
        if (!(sent instanceof Map<?, ?> m)) {
            return null;
        }
        UUID id = uuid(m.get("id"));
        if (id != null && db.find("SELECT id FROM customers WHERE id = :id", "id", id).isPresent()) {
            return id;
        }
        String name = m.get("name") == null ? "" : String.valueOf(m.get("name")).trim();
        String phone = m.get("phone") == null ? "" : String.valueOf(m.get("phone")).trim();
        String digits = phone.replaceAll("\\D", "");
        if (name.isEmpty() || digits.length() < 9 || phone.length() > 30) {
            return null;
        }
        UUID found = db.value("SELECT id FROM customers WHERE right(regexp_replace(phone, '\\D', '', 'g'), 9) = :p ORDER BY created_at LIMIT 1",
                UUID.class, "p", digits.substring(digits.length() - 9));
        if (found != null) {
            return found;
        }
        return db.insert("INSERT INTO customers (tenant_id, name, phone) VALUES (:t, :name, :phone) RETURNING id",
                "name", name.substring(0, Math.min(200, name.length())), "phone", phone);
    }

    static UUID uuid(Object o) {
        try {
            return o == null ? null : UUID.fromString(String.valueOf(o));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A whole, sensible number of containers; anything else counts as none. */
    static BigDecimal count(Object o) {
        BigDecimal n = number(o);
        return n.signum() <= 0 || n.compareTo(new BigDecimal("10000")) > 0 ? BigDecimal.ZERO : n.setScale(0, RoundingMode.DOWN);
    }

    static BigDecimal money(Object o) {
        BigDecimal n = number(o);
        return n.compareTo(new BigDecimal("1000000")) > 0 ? BigDecimal.ZERO : n.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal number(Object o) {
        try {
            return o == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    static BigDecimal nz(Object o) {
        return o == null ? BigDecimal.ZERO : (BigDecimal) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Body> bodies(Object list) {
        return list instanceof List<?> l
                ? l.stream().filter(x -> x instanceof Map).map(x -> new Body((Map<String, Object>) x)).toList()
                : List.of();
    }

    /** For the page's own actions: the same button pressed twice does it once. False when this press was already done. */
    boolean first(Body b) {
        return !b.has("key") || db.exec("INSERT INTO idempotency_keys (tenant_id, key) VALUES (:t, :k) ON CONFLICT DO NOTHING",
                "k", "empties:" + b.str("key")) == 1;
    }

    static ApiException bad(String message) {
        return ApiException.bad(message);
    }
}
