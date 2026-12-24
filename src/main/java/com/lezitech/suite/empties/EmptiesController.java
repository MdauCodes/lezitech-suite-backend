package com.lezitech.suite.empties;

import com.lezitech.suite.activity.ActivityLog;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Body;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.purchasing.PurchaseController;
import com.lezitech.suite.sales.OrderService;
import com.lezitech.suite.sales.TillRules;
import com.lezitech.suite.tenant.TenantContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The "Empties and loans" page. Cashiers lend and take back; managers and the owner count, correct and write off
 * (also enforced by RoleGuard).
 */
@RestController
@RequestMapping("/api/empties")
@Transactional
public class EmptiesController {

    private final Db db;
    private final Empties empties;
    private final ActivityLog activity;
    private final OrderService orders;
    private final PurchaseController purchases;
    private final TillRules tills;

    public EmptiesController(Db db, Empties empties, ActivityLog activity, OrderService orders, PurchaseController purchases, TillRules tills) {
        this.db = db;
        this.empties = empties;
        this.activity = activity;
        this.orders = orders;
        this.purchases = purchases;
        this.tills = tills;
    }

    private void requireOn() {
        if (!empties.enabled()) {
            throw ApiException.forbidden("Empties and loans is switched off for this business. The owner can switch it on in Settings.");
        }
    }

    @GetMapping
    public Map<String, Object> overview() {
        requireOn();
        List<Map<String, Object>> types = db.list("SELECT id, name, kind, size, unit, brand, worth, deposit FROM container_types ORDER BY kind, size, brand");
        for (Map<String, Object> t : types) {
            UUID id = Empties.uuid(t.get("id"));
            List<Map<String, Object>> products = db.list("""
                    SELECT i.id, i.name, i.container_mode AS mode, i.price, i.cost, i.track_stock,
                           coalesce((SELECT sum(qty) FROM stock_levels s WHERE s.item_id = i.id), 0) AS on_hand,
                           EXISTS (SELECT 1 FROM stock_moves m WHERE m.item_id = i.id AND m.reason NOT IN ('SALE', 'VOID')) AS counted
                    FROM items i WHERE i.container_id = :c AND i.active ORDER BY i.container_mode DESC, i.name""", "c", id);
            // Full ones: the products' own stock. Never a minus, and nothing counted says so.
            BigDecimal full = null;
            for (Map<String, Object> p : products) {
                BigDecimal onHand = (BigDecimal) p.get("onHand");
                if (!"WAIT".equals(p.get("mode")) && Boolean.TRUE.equals(p.get("trackStock")) && Boolean.TRUE.equals(p.get("counted")) && onHand.signum() >= 0) {
                    full = (full == null ? BigDecimal.ZERO : full).add(onHand);
                }
            }
            boolean counted = counted(id);
            BigDecimal empty = counted ? sum(id, "EMPTY").max(BigDecimal.ZERO) : null;
            BigDecimal out = sum(id, "CUSTOMER").max(BigDecimal.ZERO);
            // Once one has gone out, "none with customers" is known and shows as 0.
            BigDecimal withCustomers = counted || db.value("SELECT count(*) FROM container_moves WHERE container_id = :c AND place = 'CUSTOMER'",
                    Long.class, "c", id) > 0 ? out : null;
            t.put("products", products);
            t.put("full", full);
            t.put("empty", empty);
            t.put("withCustomers", withCustomers);
            t.put("total", full == null || empty == null ? null : full.add(empty).add(out));
        }

        List<Map<String, Object>> people = db.list("""
                SELECT x.customer_id, x.container_id, c.name, c.phone, t.name AS container_name, t.kind, t.size, t.unit, t.worth, t.deposit AS usual_deposit,
                       x.qty, x.deposit_held
                FROM (SELECT customer_id, container_id, sum(qty) AS qty, sum(money) AS deposit_held FROM (
                          SELECT customer_id, container_id, qty, 0 AS money FROM container_moves WHERE place = 'CUSTOMER' AND customer_id IS NOT NULL
                          UNION ALL
                          SELECT customer_id, container_id, 0, amount FROM container_deposits WHERE customer_id IS NOT NULL AND container_id IS NOT NULL
                      ) u GROUP BY customer_id, container_id) x
                JOIN customers c ON c.id = x.customer_id JOIN container_types t ON t.id = x.container_id
                WHERE x.qty > 0 OR x.deposit_held > 0
                ORDER BY c.name, t.name""");
        for (Map<String, Object> p : people) {
            p.put("since", since(Empties.uuid(p.get("containerId")), Empties.uuid(p.get("customerId"))));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("types", types);
        out.put("people", people);
        out.put("canSetUp", !unlinkedUsualProducts().isEmpty());
        return out;
    }

    private boolean counted(UUID container) {
        return db.value("SELECT count(*) FROM container_moves WHERE container_id = :c AND place = 'EMPTY' AND reason IN ('OPENING', 'COUNT')",
                Long.class, "c", container) > 0;
    }

    private BigDecimal sum(UUID container, String place) {
        return db.value("SELECT coalesce(sum(qty), 0) FROM container_moves WHERE container_id = :c AND place = :p",
                BigDecimal.class, "c", container, "p", place);
    }

    /** When the oldest container they still have went out: what came back is taken off the oldest first. */
    private Object since(UUID container, UUID customer) {
        List<Map<String, Object>> moves = db.list("""
                SELECT qty, created_at FROM container_moves WHERE container_id = :c AND customer_id = :cust AND place = 'CUSTOMER'
                ORDER BY created_at""", "c", container, "cust", customer);
        BigDecimal back = moves.stream().map(m -> (BigDecimal) m.get("qty")).filter(q -> q.signum() < 0).reduce(BigDecimal.ZERO, BigDecimal::add).negate();
        for (Map<String, Object> m : moves) {
            BigDecimal q = (BigDecimal) m.get("qty");
            if (q.signum() > 0) {
                if (q.compareTo(back) > 0) {
                    return m.get("createdAt");
                }
                back = back.subtract(q);
            }
        }
        return null;
    }

    // ---------------- containers and the products they belong to ----------------

    /** "Add a size": kind, size, kg or litres, brand (gas), what one is worth and the usual deposit. */
    @PostMapping("/types")
    public Map<String, Object> addType(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        Sized s = sized(new Body(raw));
        if (same(s, null)) {
            throw ApiException.conflict("You already have " + s.name());
        }
        return Map.of("id", empties.type(s.kind(), s.size(), s.unit(), s.brand(), s.worth(), s.deposit()));
    }

    @PutMapping("/types/{id}")
    public Map<String, Object> editType(@PathVariable UUID id, @RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        type(id);
        Sized s = sized(new Body(raw));
        if (same(s, id)) {
            throw ApiException.conflict("You already have " + s.name());
        }
        db.exec("UPDATE container_types SET kind = :k, size = :s, unit = :u2, brand = :b, name = :n, worth = :w, deposit = :d WHERE id = :id",
                "id", id, "k", s.kind(), "s", s.size(), "u2", s.unit(), "b", s.brand(), "n", s.name(), "w", s.worth(), "d", s.deposit());
        return Map.of("id", id);
    }

    record Sized(String kind, BigDecimal size, String unit, String brand, BigDecimal worth, BigDecimal deposit) {
        String name() {
            return Empties.nameOf(kind, size, unit, brand);
        }
    }

    private static Sized sized(Body b) {
        String kind = b.str("kind", "");
        if (!List.of("CYLINDER", "BOTTLE", "JERRYCAN").contains(kind)) {
            throw ApiException.bad("Choose gas cylinder, water bottle or jerrycan");
        }
        BigDecimal size = b.num("size", null);
        if (size == null || size.signum() <= 0 || size.compareTo(new BigDecimal("10000")) > 0) {
            throw ApiException.bad("Type the size, such as 6 or 18.9");
        }
        String unit = b.str("unit", "CYLINDER".equals(kind) ? "kg" : "L");
        if (!"kg".equals(unit) && !"L".equals(unit)) {
            throw ApiException.bad("The size is in kg or L");
        }
        String brand = b.str("brand", "").trim();
        if (brand.length() > 40) {
            throw ApiException.bad("Keep the brand short");
        }
        return new Sized(kind, size.setScale(2, java.math.RoundingMode.HALF_UP), unit, brand, notBelowZero(b, "worth"), notBelowZero(b, "deposit"));
    }

    private boolean same(Sized s, UUID except) {
        return db.find("""
                SELECT id FROM container_types WHERE kind = :k AND size = :s AND unit = :u2 AND lower(brand) = lower(:b)
                  AND (cast(:x as uuid) IS NULL OR id <> cast(:x as uuid))""",
                "k", s.kind(), "s", s.size(), "u2", s.unit(), "b", s.brand(), "x", except).isPresent();
    }

    private static BigDecimal notBelowZero(Body b, String key) {
        BigDecimal n = b.num(key, BigDecimal.ZERO);
        if (n.signum() < 0) {
            throw ApiException.bad("Money can't be below zero");
        }
        return n;
    }

    /** Link a product (or one size of it) to a container, or take the link off (no containerId). */
    @PostMapping("/link")
    public Map<String, Object> link(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        Body b = new Body(raw);
        UUID item = UUID.fromString(b.str("itemId"));
        db.one("Product", "SELECT id FROM items WHERE id = :id", "id", item);
        if (!b.has("containerId")) {
            db.exec("UPDATE items SET container_id = NULL, container_mode = NULL WHERE id = :id", "id", item);
            return Map.of("ok", true);
        }
        UUID container = UUID.fromString(b.str("containerId"));
        type(container);
        String mode = b.str("mode", "");
        if (!List.of("WAIT", "SWAP", "NEW").contains(mode)) {
            throw ApiException.bad("Choose filled while they wait, swapped for an empty, or customer keeps it");
        }
        db.exec("UPDATE items SET container_id = :c, container_mode = :m WHERE id = :id", "id", item, "c", container, "m", mode);
        return Map.of("ok", true);
    }

    private static final Pattern GAS_SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*kg");
    private static final Pattern WATER_SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:l\\b|litre)");
    static final List<String> BRANDS = List.of("K-Gas", "TotalEnergies", "Afrigas", "ProGas", "Hashi", "OLA", "Lake Gas", "Sea Gas", "Men Gas");

    record Usual(UUID item, String kind, BigDecimal size, String unit, String brand, String mode, BigDecimal worth) {
    }

    /** Refill-shop products not yet linked, with the container and way each would usually have, read from their names. */
    private List<Usual> unlinkedUsualProducts() {
        List<Usual> out = new ArrayList<>();
        for (Map<String, Object> i : db.list("""
                SELECT i.id, i.name, c.name AS category FROM items i LEFT JOIN categories c ON c.id = i.category_id
                WHERE i.active AND i.container_id IS NULL AND i.variant_axes IS NULL""")) {
            String n = ((String) i.get("name")).toLowerCase();
            String all = n + " " + String.valueOf(i.get("category")).toLowerCase();
            UUID id = Empties.uuid(i.get("id"));
            Matcher kg = GAS_SIZE.matcher(n);
            Matcher litres = WATER_SIZE.matcher(n);
            if (all.contains("gas") && kg.find()) {
                BigDecimal size = new BigDecimal(kg.group(1));
                String brand = BRANDS.stream().filter(x -> n.contains(x.toLowerCase())).findFirst().orElse("");
                BigDecimal worth = new BigDecimal(size.doubleValue() <= 6 ? "3000" : "5000");
                if (n.contains("refill")) {
                    out.add(new Usual(id, "CYLINDER", size, "kg", brand, "SWAP", worth));
                } else if (n.contains("cylinder with gas") || n.startsWith("new ") && n.contains("cylinder")) {
                    out.add(new Usual(id, "CYLINDER", size, "kg", brand, "NEW", worth));
                }
            } else if ((all.contains("water") || n.contains("jerrycan")) && !n.contains("empty") && litres.find()) {
                BigDecimal size = new BigDecimal(litres.group(1));
                String kind = n.contains("jerrycan") ? "JERRYCAN" : "BOTTLE";
                // Small bottles of drinking water are simply sold; only the big ones come back.
                if (size.compareTo(new BigDecimal("5")) < 0) {
                    continue;
                }
                if (n.startsWith("new ")) {
                    out.add(new Usual(id, kind, size, "L", "", "NEW", new BigDecimal("500")));
                } else if (n.contains("refill")) {
                    out.add(new Usual(id, kind, size, "L", "", "WAIT", new BigDecimal("500")));
                }
            }
        }
        return out;
    }

    /** One tap: the usual cylinders and bottles for the products already on the till. Changes no product that is linked. */
    @PostMapping("/setup")
    public Map<String, Object> setUp() {
        TenantContext.requireRole("MANAGER");
        requireOn();
        List<Usual> usual = unlinkedUsualProducts();
        for (Usual u : usual) {
            UUID type = empties.type(u.kind(), u.size(), u.unit(), u.brand(), u.worth(), BigDecimal.ZERO);
            db.exec("UPDATE items SET container_id = :c, container_mode = :m WHERE id = :id", "id", u.item(), "c", type, "m", u.mode());
        }
        return Map.of("linked", usual.size());
    }

    private Map<String, Object> type(UUID id) {
        return db.one("Container", "SELECT * FROM container_types WHERE id = :id", "id", id);
    }

    // ---------------- counting ----------------

    /** Empties counted on hand. The first count is the opening one; later ones are corrections, and a shortage is logged. */
    @PostMapping("/count")
    public Map<String, Object> count(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        Body b = new Body(raw);
        UUID id = UUID.fromString(b.str("containerId"));
        Map<String, Object> t = db.one("Container", "SELECT * FROM container_types WHERE id = :id FOR UPDATE", "id", id);
        BigDecimal found = wholeNumber(b, "empties");
        boolean before = counted(id);
        BigDecimal diff = found.subtract(sum(id, "EMPTY"));
        BigDecimal shortBy = before && diff.signum() < 0 ? diff.negate() : BigDecimal.ZERO;
        BigDecimal value = shortBy.multiply((BigDecimal) t.get("worth"));
        empties.move(id, "EMPTY", diff, before ? "COUNT" : "OPENING", null, null, shortBy.signum() > 0 ? value : null, b.str("note", null));
        if (shortBy.signum() > 0) {
            activity.record("EMPTIES_SHORT", ActivityLog.CONCERN, "Empties count: " + Empties.plain(shortBy) + " × " + t.get("name")
                    + " missing, worth KES " + Empties.plain(value), null, null, value, null, Map.of("container", id.toString()));
        }
        return Map.of("ok", true);
    }

    /** Containers a customer already had before the record began. */
    @PostMapping("/opening")
    public Map<String, Object> opening(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        Body b = new Body(raw);
        UUID id = UUID.fromString(b.str("containerId"));
        type(id);
        BigDecimal qty = moreThanZero(b);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        UUID customer = empties.customer(raw.get("customer"));
        if (customer == null) {
            throw ApiException.bad("Enter the customer's name and phone number");
        }
        empties.move(id, "CUSTOMER", qty, "OPENING", customer, null, null, null);
        return Map.of("ok", true);
    }

    private static BigDecimal wholeNumber(Body b, String key) {
        BigDecimal n = b.num(key);
        if (n.signum() < 0 || n.stripTrailingZeros().scale() > 0 || n.compareTo(new BigDecimal("100000")) > 0) {
            throw ApiException.bad("Enter a whole number, 0 or more");
        }
        return n;
    }

    private static BigDecimal moreThanZero(Body b) {
        BigDecimal n = wholeNumber(b, "qty");
        if (n.signum() == 0) {
            throw ApiException.bad("Enter how many");
        }
        return n;
    }

    // ---------------- they brought it back, they lost it ----------------

    /** The customer's row is held while what they have is checked, so two tills can't take the same one back twice. */
    private void lockCustomer(UUID customer) {
        db.one("Customer", "SELECT id FROM customers WHERE id = :id FOR UPDATE", "id", customer);
    }

    private BigDecimal held(UUID container, UUID customer, BigDecimal qty) {
        BigDecimal held = empties.held(container, customer);
        if (qty.compareTo(held) > 0) {
            throw ApiException.conflict("They have " + Empties.plain(held.max(BigDecimal.ZERO)) + " of these, not " + Empties.plain(qty));
        }
        return held;
    }

    private BigDecimal depositHeld(UUID container, UUID customer) {
        return db.value("SELECT coalesce(sum(amount), 0) FROM container_deposits WHERE container_id = :c AND customer_id = :cust",
                BigDecimal.class, "c", container, "cust", customer);
    }

    @PostMapping("/return")
    public Map<String, Object> giveBack(@RequestBody Map<String, Object> raw) {
        requireOn();
        Body b = new Body(raw);
        UUID id = UUID.fromString(b.str("containerId"));
        UUID customer = UUID.fromString(b.str("customerId"));
        type(id);
        BigDecimal qty = moreThanZero(b);
        lockCustomer(customer);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        held(id, customer, qty);
        // They may hand back another brand's empty of the same size: that brand is what is now in the shop.
        UUID as = b.has("broughtAs") ? UUID.fromString(b.str("broughtAs")) : id;
        if (!as.equals(id) && !empties.sameSize(id, as)) {
            throw ApiException.bad("Only an empty of the same size can be taken back. A different size stays on their name.");
        }
        empties.move(id, "CUSTOMER", qty.negate(), "RETURNED", customer, null, null, null);
        empties.move(as, "EMPTY", qty, "RETURNED", customer, null, null, null);
        payBack(id, customer, b.num("deposit", BigDecimal.ZERO), b.str("method", "CASH"), b.str("reference", null));
        return Map.of("ok", true);
    }

    private void payBack(UUID container, UUID customer, BigDecimal amount, String method, String reference) {
        if (amount.signum() == 0) {
            return;
        }
        BigDecimal held = depositHeld(container, customer);
        if (amount.signum() < 0 || amount.compareTo(held) > 0) {
            throw ApiException.bad("Their deposit is KES " + Empties.plain(held.max(BigDecimal.ZERO)) + ", so no more than that can go back");
        }
        empties.deposit(container, customer, null, "BACK", amount.negate(), outMethod(method), reference);
    }

    /** Money going out: cash must come from an open till. */
    private String outMethod(String method) {
        if ("MPESA".equalsIgnoreCase(method)) {
            return "MPESA";
        }
        tills.requireOpenTill();
        return "CASH";
    }

    /**
     * A container that isn't coming back. KEEP: the shop keeps the deposit, up to what the lost ones are worth.
     * SELL: the customer pays what it is worth (an ordinary sale, no stock moves) and any deposit goes back.
     */
    @PostMapping("/lost")
    public Map<String, Object> lost(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        Body b = new Body(raw);
        UUID id = UUID.fromString(b.str("containerId"));
        UUID customer = UUID.fromString(b.str("customerId"));
        Map<String, Object> t = type(id);
        BigDecimal qty = moreThanZero(b);
        String how = b.str("how", "");
        if (!"KEEP".equals(how) && !"SELL".equals(how)) {
            throw ApiException.bad("Choose: keep the deposit, or sell them the container");
        }
        lockCustomer(customer);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        BigDecimal had = held(id, customer, qty);
        BigDecimal worth = ((BigDecimal) t.get("worth")).multiply(qty);
        BigDecimal deposit = depositHeld(id, customer).max(BigDecimal.ZERO);
        // Their share of the deposit for the ones being written off.
        BigDecimal share = qty.compareTo(had) == 0 ? deposit : deposit.multiply(qty).divide(had, 2, java.math.RoundingMode.HALF_UP);
        String name = db.value("SELECT name FROM customers WHERE id = :id", String.class, "id", customer);
        Map<String, Object> out = new LinkedHashMap<>();
        if ("SELL".equals(how)) {
            if (worth.signum() <= 0) {
                throw ApiException.bad("Say what one " + t.get("name") + " is worth first");
            }
            out.put("orderId", sell(id, (String) t.get("name"), (BigDecimal) t.get("worth"), qty, name, b));
            out.put("depositBack", share);
            if (share.signum() > 0) {
                empties.deposit(id, customer, null, "BACK", share.negate(), outMethod(b.str("method", "CASH")), b.str("reference", null));
            }
        } else if (share.signum() > 0) {
            empties.deposit(id, customer, null, "KEPT", share.negate(), "NONE", null);
        }
        empties.move(id, "CUSTOMER", qty.negate(), "LOST", customer, null, worth, null);
        activity.record("EMPTIES_LOST", ActivityLog.CONCERN, name + " lost " + Empties.plain(qty) + " × " + t.get("name") + ", worth KES "
                        + Empties.plain(worth) + ("SELL".equals(how) ? " (they paid for it)" : " (deposit kept: KES " + Empties.plain(share) + ")"),
                null, null, worth, null, Map.of("container", id.toString()));
        return out;
    }

    private Object sell(UUID container, String what, BigDecimal price, BigDecimal qty, String customerName, Body b) {
        BigDecimal tax = db.value("SELECT tax_rate FROM items WHERE container_id = :c AND container_mode = 'NEW' ORDER BY created_at LIMIT 1",
                BigDecimal.class, "c", container);
        Body order = new Body(Map.of("customerLabel", customerName == null ? "" : customerName, "lines", List.of(Map.of(
                "name", what + " (lost)", "unitPrice", price, "qty", qty, "taxRate", tax == null ? new BigDecimal("16") : tax))));
        UUID orderId = orders.createTrusted(order);
        String method = "MPESA".equalsIgnoreCase(b.str("method", "CASH")) ? "MPESA" : "CASH";
        Map<String, Object> payment = new LinkedHashMap<>(Map.of("method", method, "amount", price.multiply(qty)));
        if (b.has("reference")) {
            payment.put("reference", b.str("reference"));
        }
        orders.pay(orderId, new Body(Map.of("payments", List.of(payment))));
        return orderId;
    }

    /** A deposit given back on its own: after a refund, or when the containers are already back. */
    @PostMapping("/deposits/back")
    public Map<String, Object> depositBack(@RequestBody Map<String, Object> raw) {
        requireOn();
        Body b = new Body(raw);
        if (b.has("orderId")) {
            UUID order = UUID.fromString(b.str("orderId"));
            db.one("Order", "SELECT id FROM orders WHERE id = :id FOR UPDATE", "id", order);
            if (!empties.first(b)) {
                return Map.of("ok", true);
            }
            List<Map<String, Object>> rows = db.list("""
                    SELECT container_id, customer_id, sum(amount) AS amount FROM container_deposits WHERE order_id = :o
                    GROUP BY container_id, customer_id HAVING sum(amount) > 0""", "o", order);
            BigDecimal total = BigDecimal.ZERO;
            for (Map<String, Object> r : rows) {
                BigDecimal amount = (BigDecimal) r.get("amount");
                // Part of it may have gone back already from the page, which records no sale number.
                if (r.get("customerId") != null && r.get("containerId") != null) {
                    amount = amount.min(depositHeld(Empties.uuid(r.get("containerId")), Empties.uuid(r.get("customerId"))));
                }
                if (amount.signum() > 0) {
                    empties.deposit(Empties.uuid(r.get("containerId")), Empties.uuid(r.get("customerId")), order, "BACK", amount.negate(),
                            outMethod(b.str("method", "CASH")), b.str("reference", null));
                    total = total.add(amount);
                }
            }
            if (total.signum() == 0) {
                throw ApiException.conflict("That deposit has already been given back");
            }
            return Map.of("amount", total);
        }
        UUID id = UUID.fromString(b.str("containerId"));
        UUID customer = UUID.fromString(b.str("customerId"));
        lockCustomer(customer);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        payBack(id, customer, b.num("amount"), b.str("method", "CASH"), b.str("reference", null));
        return Map.of("ok", true);
    }

    // ---------------- swap with the supplier ----------------

    /** Empties out, full ones in at the buying price, received the normal way. */
    @PostMapping("/supplier")
    public Map<String, Object> supplier(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER", "STOREKEEPER");
        requireOn();
        Body b = new Body(raw);
        UUID id = UUID.fromString(b.str("containerId"));
        db.one("Container", "SELECT id FROM container_types WHERE id = :id FOR UPDATE", "id", id);
        UUID item = UUID.fromString(b.str("itemId"));
        db.one("Product", "SELECT id FROM items WHERE id = :i AND container_id = :c AND container_mode <> 'WAIT'", "i", item, "c", id);
        BigDecimal qty = moreThanZero(b);
        BigDecimal cost = b.num("unitCost");
        if (cost.signum() < 0) {
            throw ApiException.bad("The buying price can't be below zero");
        }
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        BigDecimal have = sum(id, "EMPTY");
        if (counted(id) && qty.compareTo(have) > 0) {
            throw ApiException.conflict("You have " + Empties.plain(have.max(BigDecimal.ZERO)) + " empties counted. Count them first if that is wrong.");
        }
        Map<String, Object> po = new LinkedHashMap<>(Map.of("note", "Swapped empties for full ones",
                "lines", List.of(Map.of("itemId", item.toString(), "qty", qty, "unitCost", cost))));
        if (b.has("supplierId")) {
            db.one("Supplier", "SELECT id FROM suppliers WHERE id = :id", "id", UUID.fromString(b.str("supplierId")));
            po.put("supplierId", b.str("supplierId"));
        }
        UUID purchase = Empties.uuid(purchases.create(po).get("id"));
        purchases.receive(purchase, null);
        empties.move(id, "EMPTY", qty.negate(), "SUPPLIER", null, null, null, null);
        return Map.of("purchaseId", purchase);
    }
}
