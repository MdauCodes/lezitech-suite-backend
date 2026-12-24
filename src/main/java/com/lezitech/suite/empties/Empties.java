package com.lezitech.suite.empties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Body;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.sales.TillRules;
import com.lezitech.suite.sector.SectorCatalog;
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

    public Empties(Db db, JdbcTemplate jdbc, ObjectMapper json, SectorCatalog sectors, TillRules tills) {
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

    // ---------------- the sale ----------------

    /**
     * What the till was told, sent beside a sale or its payment:
     * {customer:{id | name, phone}, lines:[{itemId, brought, lent}], deposits:[{containerId, amount, method, reference}]}.
     * "brought" is a number (the product's own container) or [{containerId, qty}] when the empties are other brands.
     * Only the same kind and size counts; anything else is left unanswered.
     * The answers wait on the order lines until the sale closes; a deposit is recorded now, as the money is taken now.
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
        UUID customer = customer(e.raw("customer"));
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
            for (Map<String, Object> l : db.list("""
                    SELECT id, qty * coalesce(pack_size, 1) AS qty, empties_lent FROM order_lines
                    WHERE order_id = :o AND item_id = :i ORDER BY created_at, id""", "o", orderId, "i", item)) {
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
                    }
                }
                BigDecimal x = lent.min(room);
                lent = lent.subtract(x);
                if (took.isEmpty() && x.signum() == 0) {
                    continue;
                }
                db.exec("UPDATE order_lines SET empties_brought = cast(:b as jsonb), empties_lent = :x, empties_customer_id = :c WHERE id = :id",
                        "id", l.get("id"), "b", db.toJson(took), "x", x, "c", x.signum() > 0 ? customer : null);
            }
        }
        takeDeposits(orderId, e, customer, sale.has("offlineAt"));
    }

    private void takeDeposits(UUID orderId, Body e, UUID customer, boolean offline) {
        List<Body> deposits = bodies(e.raw("deposits"));
        if (deposits.isEmpty()) {
            return;
        }
        // The same sale sent twice (saved, then paid) takes the deposit once.
        if (db.value("SELECT count(*) FROM container_deposits WHERE order_id = :o AND kind = 'TAKEN'", Long.class, "o", orderId) > 0) {
            return;
        }
        for (Body d : deposits) {
            BigDecimal amount = money(d.raw("amount"));
            if (amount.signum() <= 0) {
                continue;
            }
            String method = "MPESA".equalsIgnoreCase(String.valueOf(d.raw("method"))) ? "MPESA" : "CASH";
            // Cash has to land in somebody's till count. A sale rung up offline already happened.
            if ("CASH".equals(method) && !offline) {
                tills.requireOpenTill();
            }
            UUID container = uuid(d.raw("containerId"));
            if (container != null && db.find("SELECT id FROM container_types WHERE id = :id", "id", container).isEmpty()) {
                container = null;
            }
            String ref = d.raw("reference") == null ? null : String.valueOf(d.raw("reference")).trim();
            deposit(container, customer, orderId, "TAKEN", amount, method, ref);
        }
    }

    /** One line in the deposit record, in the current person's till if they have one open. */
    void deposit(UUID container, UUID customer, UUID order, String kind, BigDecimal amount, String method, String reference) {
        UUID shift = db.value("SELECT id FROM shifts WHERE user_id = :u AND status = 'OPEN' LIMIT 1", UUID.class);
        db.exec("""
                INSERT INTO container_deposits (tenant_id, container_id, customer_id, order_id, kind, amount, method, reference,
                                                shift_id, user_id, user_name)
                VALUES (:t, :c, :cust, :o, :k, :a, :m, :ref, :shift, :u, :name)""",
                "c", container, "cust", customer, "o", order, "k", kind, "a", amount, "m", method,
                "ref", reference == null || reference.isEmpty() ? null : reference.substring(0, Math.min(60, reference.length())),
                "shift", "KEPT".equals(kind) ? null : shift, "name", who());
    }

    void move(UUID container, String place, BigDecimal qty, String reason, UUID customer, UUID order, BigDecimal worth, String note) {
        db.exec("""
                INSERT INTO container_moves (tenant_id, container_id, place, qty, reason, customer_id, order_id, worth, note, user_id, user_name)
                VALUES (:t, :c, :place, :qty, :reason, :cust, :o, :worth, :note, :u, :name)""",
                "c", container, "place", place, "qty", qty, "reason", reason, "cust", customer, "o", order, "worth", worth,
                "note", note == null ? null : note.substring(0, Math.min(300, note.length())), "name", who());
    }

    private static String who() {
        TenantContext.Caller c = TenantContext.callerOrNull();
        return c == null ? null : c.name();
    }

    /** The sale is closing (paid or on account): move what was answered, and note the rest as not asked. */
    public void closed(UUID orderId) {
        boolean on = enabled();
        for (Map<String, Object> l : db.list("""
                SELECT i.container_id, l.qty * coalesce(l.pack_size, 1) AS qty, l.empties_brought::text AS brought,
                       l.empties_lent, l.empties_customer_id
                FROM order_lines l JOIN items i ON i.id = l.item_id
                WHERE l.order_id = :o AND i.container_mode = 'SWAP' AND i.container_id IS NOT NULL""", "o", orderId)) {
            boolean answered = l.get("emptiesLent") != null;
            if (!on && !answered) {
                continue;
            }
            UUID container = uuid(l.get("containerId"));
            BigDecimal qty = ((BigDecimal) l.get("qty")).max(BigDecimal.ZERO);
            // The quantity may have been lowered after the question was answered.
            BigDecimal lent = nz(l.get("emptiesLent")).min(qty);
            BigDecimal rest = qty.subtract(lent);
            for (JsonNode x : read((String) l.get("brought"))) {
                UUID as = uuid(x.path("id").asText());
                BigDecimal n = x.path("qty").decimalValue().min(rest);
                if (n.signum() > 0 && as != null && sameSize(container, as)) {
                    move(as, "EMPTY", n, "SALE_BROUGHT", null, orderId, null, null);
                    rest = rest.subtract(n);
                }
            }
            if (lent.signum() > 0) {
                move(container, "CUSTOMER", lent, "SALE_LENT", uuid(l.get("emptiesCustomerId")), orderId, null, null);
            }
            if (rest.signum() > 0) {
                move(container, "NONE", rest, "NOT_ASKED", null, orderId, null, null);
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
                "k", kind, "s", size, "u2", unit, "b", b, "n", nameOf(kind, size, unit, b), "w", worth, "d", deposit);
    }

    /**
     * A refunded sale: the moves it made are undone. A lent container still out comes off the customer; one already
     * brought back is in the empties, and goes out of them again.
     */
    public void refunded(UUID orderId) {
        for (Map<String, Object> m : db.list("""
                SELECT container_id, customer_id, reason, sum(qty) AS qty FROM container_moves
                WHERE order_id = :o AND reason IN ('SALE_BROUGHT', 'SALE_LENT') GROUP BY container_id, customer_id, reason""", "o", orderId)) {
            UUID container = uuid(m.get("containerId"));
            UUID customer = uuid(m.get("customerId"));
            BigDecimal qty = (BigDecimal) m.get("qty");
            if ("SALE_BROUGHT".equals(m.get("reason"))) {
                move(container, "EMPTY", qty.negate(), "REVERSED", null, orderId, null, null);
                continue;
            }
            BigDecimal out = customer == null ? qty : held(container, customer).max(BigDecimal.ZERO).min(qty);
            if (out.signum() > 0) {
                move(container, "CUSTOMER", out.negate(), "REVERSED", customer, orderId, null, null);
            }
            if (qty.subtract(out).signum() > 0) {
                move(container, "EMPTY", out.subtract(qty), "REVERSED", null, orderId, null, null);
            }
        }
    }

    /** A bill cancelled before it was paid: no sale happened, so a deposit taken for it goes straight back. */
    public void cancelled(UUID orderId) {
        for (Map<String, Object> d : db.list("""
                SELECT container_id, customer_id, method, sum(amount) AS amount FROM container_deposits
                WHERE order_id = :o GROUP BY container_id, customer_id, method HAVING sum(amount) > 0""", "o", orderId)) {
            deposit(uuid(d.get("containerId")), uuid(d.get("customerId")), orderId, "BACK", ((BigDecimal) d.get("amount")).negate(),
                    (String) d.get("method"), null);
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

    // ---------------- counts ----------------

    BigDecimal held(UUID container, UUID customer) {
        return db.value("SELECT coalesce(sum(qty), 0) FROM container_moves WHERE container_id = :c AND customer_id = :cust AND place = 'CUSTOMER'",
                BigDecimal.class, "c", container, "cust", customer);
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
