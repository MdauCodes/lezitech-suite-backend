package com.lezitech.suite.empties;

import com.lezitech.suite.activity.ActivityLog;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Body;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.purchasing.PurchaseController;
import com.lezitech.suite.sales.ApprovalService;
import com.lezitech.suite.sales.CashGiven;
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
    private final ApprovalService approvals;
    private final CashGiven cashGiven;

    public EmptiesController(Db db, Empties empties, ActivityLog activity, OrderService orders, PurchaseController purchases, TillRules tills,
                             ApprovalService approvals, CashGiven cashGiven) {
        this.cashGiven = cashGiven;
        this.approvals = approvals;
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

    /**
     * The branch this person's counts are for. Staff work at their branch (the main place when they have none);
     * an owner or manager with no branch of their own sees them all (null).
     */
    private UUID scope() {
        UUID mine = db.value("SELECT l.id FROM users u JOIN locations l ON l.id = u.location_id WHERE u.id = :u AND l.active", UUID.class);
        if (mine != null) {
            return mine;
        }
        String role = TenantContext.caller().role();
        return "OWNER".equals(role) || "MANAGER".equals(role) ? null : empties.here();
    }

    /** Where a correction applies: the person's own branch; only someone who sees all branches may name another. */
    private UUID placeFor(Body b) {
        UUID mine = scope();
        UUID said = b.has("locationId") && !b.str("locationId").isBlank() ? UUID.fromString(b.str("locationId")) : null;
        if (said == null) {
            return mine != null ? mine : empties.here();
        }
        db.one("Branch", "SELECT id FROM locations WHERE id = :id", "id", said);
        if (mine != null && !mine.equals(said)) {
            throw ApiException.forbidden("You work at another branch, so you can't change that one's count.");
        }
        return said;
    }

    @GetMapping
    public Map<String, Object> overview() {
        requireOn();
        UUID scope = scope();
        String role = TenantContext.caller().role();
        boolean seesPhones = "OWNER".equals(role) || "MANAGER".equals(role) || "CASHIER".equals(role);
        List<Map<String, Object>> types = db.list("SELECT id, name, kind, size, unit, brand, worth, deposit FROM container_types ORDER BY kind, size, brand");
        for (Map<String, Object> t : types) {
            UUID id = Empties.uuid(t.get("id"));
            List<Map<String, Object>> products = db.list("""
                    SELECT i.id, i.name, i.container_mode AS mode, i.price, i.cost, i.track_stock,
                           coalesce((SELECT sum(qty) FROM stock_levels s WHERE s.item_id = i.id
                                     AND (cast(:loc as uuid) IS NULL OR s.location_id = cast(:loc as uuid))), 0) AS on_hand,
                           EXISTS (SELECT 1 FROM stock_moves m WHERE m.item_id = i.id AND m.reason NOT IN ('SALE', 'VOID')) AS counted
                    FROM items i WHERE i.container_id = :c AND i.active ORDER BY i.container_mode DESC, i.name""", "c", id, "loc", scope);
            // Full ones: the products' own stock. Never a minus, and nothing counted says so.
            BigDecimal full = null;
            for (Map<String, Object> p : products) {
                BigDecimal onHand = (BigDecimal) p.get("onHand");
                if (!"WAIT".equals(p.get("mode")) && Boolean.TRUE.equals(p.get("trackStock")) && Boolean.TRUE.equals(p.get("counted")) && onHand.signum() >= 0) {
                    full = (full == null ? BigDecimal.ZERO : full).add(onHand);
                }
            }
            boolean counted = counted(id, scope);
            BigDecimal empty = counted ? sum(id, "EMPTY", scope).max(BigDecimal.ZERO) : null;
            BigDecimal out = sum(id, "CUSTOMER", scope).max(BigDecimal.ZERO);
            // Once one has gone out, "none with customers" is known and shows as 0.
            BigDecimal withCustomers = counted || db.value("""
                    SELECT count(*) FROM container_moves WHERE container_id = :c AND place = 'CUSTOMER'
                      AND (cast(:loc as uuid) IS NULL OR location_id = cast(:loc as uuid))""",
                    Long.class, "c", id, "loc", scope) > 0 ? out : null;
            t.put("products", products);
            t.put("full", full);
            t.put("empty", empty);
            t.put("withCustomers", withCustomers);
            t.put("total", full == null || empty == null ? null : full.add(empty).add(out));
            t.put("maxDeposit", Empties.depositLimit((String) t.get("kind"), (BigDecimal) t.get("size"), (String) t.get("unit")));
        }

        // Everyone's loans at once, whatever the number of borrowers.
        Map<String, List<Map<String, Object>>> moves = new LinkedHashMap<>();
        for (Map<String, Object> m : db.list("""
                SELECT customer_id, container_id, qty, serial, location_id, created_at FROM container_moves
                WHERE place = 'CUSTOMER' AND customer_id IS NOT NULL ORDER BY created_at""")) {
            moves.computeIfAbsent(m.get("customerId") + ":" + m.get("containerId"), k -> new ArrayList<>()).add(m);
        }
        Map<String, String> branches = new LinkedHashMap<>();
        for (Map<String, Object> l : db.list("""
                SELECT id, name FROM locations WHERE parent_id IS NULL AND active AND (kind = 'SHOP' OR is_default)
                ORDER BY is_default DESC, name""")) {
            branches.put(String.valueOf(l.get("id")), (String) l.get("name"));
        }
        List<Map<String, Object>> people = db.list("""
                SELECT x.customer_id, x.container_id, c.name, c.phone, t.name AS container_name, t.kind, t.size, t.unit, t.worth, t.deposit AS usual_deposit,
                       x.qty, x.deposit_held
                FROM (SELECT customer_id, container_id, sum(qty) AS qty, sum(money) AS deposit_held FROM (
                          SELECT customer_id, container_id, qty, 0 AS money FROM container_moves WHERE place = 'CUSTOMER' AND customer_id IS NOT NULL
                          UNION ALL
                          SELECT k.customer_id, k.container_id, 0, k.amount FROM container_deposits k LEFT JOIN orders o ON o.id = k.order_id
                          WHERE k.customer_id IS NOT NULL AND k.container_id IS NOT NULL AND o.status IS DISTINCT FROM 'OPEN'
                      ) u GROUP BY customer_id, container_id) x
                JOIN customers c ON c.id = x.customer_id JOIN container_types t ON t.id = x.container_id
                WHERE x.qty > 0 OR x.deposit_held > 0
                ORDER BY c.name, t.name""");
        for (Map<String, Object> p : people) {
            List<Empties.Out> out = Empties.outstanding(moves.getOrDefault(p.get("customerId") + ":" + p.get("containerId"), List.of()));
            p.put("since", out.isEmpty() ? null : out.get(0).since);
            p.put("serials", out.stream().map(o -> o.serial).filter(java.util.Objects::nonNull).distinct().toList());
            Map<String, BigDecimal> at = new LinkedHashMap<>();
            out.forEach(o -> at.merge(String.valueOf(o.place), o.qty, BigDecimal::add));
            p.put("places", at);
            p.put("lentAt", at.keySet().stream().map(branches::get).filter(java.util.Objects::nonNull).toList());
            if (!seesPhones) {
                p.put("phone", null);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("types", types);
        out.put("people", people);
        out.put("branches", branches.entrySet().stream().map(e -> Map.of("id", e.getKey(), "name", e.getValue())).toList());
        out.put("myBranch", scope);
        out.put("otherBrands", empties.otherBrands());
        out.put("canSetUp", !unlinkedUsualProducts().isEmpty());
        return out;
    }

    private boolean counted(UUID container, UUID place) {
        return db.value("""
                SELECT count(*) FROM container_moves WHERE container_id = :c AND place = 'EMPTY' AND reason IN ('OPENING', 'COUNT')
                  AND (cast(:loc as uuid) IS NULL OR location_id = cast(:loc as uuid))""",
                Long.class, "c", container, "loc", place) > 0;
    }

    private BigDecimal sum(UUID container, String what, UUID place) {
        return db.value("""
                SELECT coalesce(sum(qty), 0) FROM container_moves WHERE container_id = :c AND place = :p
                  AND (cast(:loc as uuid) IS NULL OR location_id = cast(:loc as uuid))""",
                BigDecimal.class, "c", container, "p", what, "loc", place);
    }

    private List<Empties.Out> outstanding(UUID container, UUID customer) {
        return Empties.outstanding(db.list("""
                SELECT qty, serial, location_id, created_at FROM container_moves
                WHERE container_id = :c AND customer_id = :cust AND place = 'CUSTOMER' ORDER BY created_at""",
                "c", container, "cust", customer));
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
        BigDecimal limit = Empties.depositLimit(kind, size, unit);
        BigDecimal deposit = b.has("deposit") || limit == null ? notBelowZero(b, "deposit") : limit;
        if (limit != null && deposit.compareTo(limit) > 0) {
            throw ApiException.bad(Empties.overLimit(Empties.plain(size) + "kg", limit));
        }
        return new Sized(kind, size.setScale(2, java.math.RoundingMode.HALF_UP), unit, brand, notBelowZero(b, "worth"), deposit);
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
            Matcher kg = GasRefills.GAS_SIZE.matcher(n);
            Matcher litres = WATER_SIZE.matcher(n);
            if (all.contains("gas") && kg.find()) {
                BigDecimal size = new BigDecimal(kg.group(1));
                String brand = BRANDS.stream().filter(x -> n.contains(x.toLowerCase())).findFirst().orElse("");
                BigDecimal worth = new BigDecimal(size.doubleValue() <= 6 ? "3000" : "5000");
                if (GasRefills.soundsLike((String) i.get("name"), String.valueOf(i.get("category")))) {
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
            UUID type = empties.type(u.kind(), u.size(), u.unit(), u.brand(), u.worth(), null);
            db.exec("UPDATE items SET container_id = :c, container_mode = :m WHERE id = :id", "id", u.item(), "c", type, "m", u.mode());
        }
        return Map.of("linked", usual.size());
    }

    private Map<String, Object> type(UUID id) {
        return db.one("Container", "SELECT * FROM container_types WHERE id = :id", "id", id);
    }

    // ---------------- counting ----------------

    /**
     * {containerId, locationId?, empties?, people:[{customerId, qty}], note}. Empties counted on hand (the first count
     * is the opening one; a later shortage is logged) and what each customer really has. Full ones are counted the
     * normal stock way.
     */
    @PostMapping("/count")
    public Map<String, Object> count(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        Body b = new Body(raw);
        UUID id = UUID.fromString(b.str("containerId"));
        Map<String, Object> t = db.one("Container", "SELECT * FROM container_types WHERE id = :id FOR UPDATE", "id", id);
        UUID place = placeFor(b);
        String note = b.str("note", null);
        if (b.has("empties")) {
            BigDecimal found = wholeNumber(b, "empties");
            boolean before = counted(id, place);
            BigDecimal diff = found.subtract(sum(id, "EMPTY", place));
            BigDecimal shortBy = before && diff.signum() < 0 ? diff.negate() : BigDecimal.ZERO;
            BigDecimal value = shortBy.multiply((BigDecimal) t.get("worth"));
            empties.move(id, "EMPTY", diff, before ? "COUNT" : "OPENING", null, null, shortBy.signum() > 0 ? value : null, note, place, null, null, null);
            if (shortBy.signum() > 0) {
                activity.record("EMPTIES_SHORT", ActivityLog.CONCERN, "Empties count: " + Empties.plain(shortBy) + " × " + t.get("name")
                        + " missing, worth KES " + Empties.plain(value), null, null, value, null, Map.of("container", id.toString()));
            }
        }
        for (Map<String, Object> one : b.list("people")) {
            Body p = new Body(one);
            UUID customer = UUID.fromString(p.str("customerId"));
            empties.lock(customer);
            BigDecimal now = wholeNumber(p, "qty");
            BigDecimal had = outstanding(id, customer).stream().filter(o -> place.equals(o.place)).map(o -> o.qty).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal diff = now.subtract(had);
            if (diff.signum() == 0) {
                continue;
            }
            empties.move(id, "CUSTOMER", diff, "CORRECT", customer, null, null, note, place, null, null, null);
            String name = db.value("SELECT name FROM customers WHERE id = :id", String.class, "id", customer);
            activity.record("EMPTIES_CORRECTED", ActivityLog.CONCERN, "Corrected what " + name + " has of " + t.get("name") + " from "
                    + Empties.plain(had) + " to " + Empties.plain(now) + (note == null || note.isBlank() ? "" : ": " + note),
                    null, null, null, null, Map.of("container", id.toString(), "customer", customer.toString()));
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
        UUID place = placeFor(b);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        UUID customer = empties.customer(raw.get("customer"));
        if (customer == null) {
            throw ApiException.bad("Enter the customer's name and phone number");
        }
        empties.move(id, "CUSTOMER", qty, "OPENING", customer, null, null, null, place, null, Empties.serial(raw.get("serial")), null);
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

    private BigDecimal held(UUID container, UUID customer, BigDecimal qty) {
        BigDecimal held = empties.held(container, customer);
        if (qty.compareTo(held) > 0) {
            throw ApiException.conflict("They have " + Empties.plain(held.max(BigDecimal.ZERO)) + " of these, not " + Empties.plain(qty));
        }
        return held;
    }

    /** The part of the deposit that belongs to {@code qty} of the {@code had} containers they have. */
    private static BigDecimal share(BigDecimal deposit, BigDecimal qty, BigDecimal had) {
        return qty.compareTo(had) >= 0 ? deposit : deposit.multiply(qty).divide(had, 2, java.math.RoundingMode.HALF_UP);
    }

    /** Takes {@code qty} off what they have, off the matching serial first; returns how much came from each lending branch. */
    private Map<UUID, BigDecimal> takenFrom(List<Empties.Out> out, BigDecimal qty, String serial) {
        Map<UUID, BigDecimal> from = new LinkedHashMap<>();
        BigDecimal left = qty;
        for (int pass = 0; pass < 2; pass++) {
            for (Empties.Out o : out) {
                if (left.signum() > 0 && o.qty.signum() > 0 && (pass == 1 || (serial != null && serial.equals(o.serial)))) {
                    BigDecimal n = left.min(o.qty);
                    o.qty = o.qty.subtract(n);
                    left = left.subtract(n);
                    from.merge(o.place, n, BigDecimal::add);
                }
            }
        }
        return from;
    }

    /**
     * {containerId, customerId, qty, deposit?, method, reference?, broughtAs?, serial?, returnedBy?, key}. Allowed at
     * any branch: it is recorded here, with the branch it was lent from. Only this container's share of the deposit goes
     * back, and for a cylinder all of that share.
     */
    @PostMapping("/return")
    public Map<String, Object> giveBack(@RequestBody Map<String, Object> raw) {
        requireOn();
        Body b = new Body(raw);
        // A typed code is locked before any row, as everywhere that writes one.
        cashGiven.lockCodes(java.util.Collections.singletonList(b.str("reference", null)));
        UUID id = UUID.fromString(b.str("containerId"));
        UUID customer = UUID.fromString(b.str("customerId"));
        Map<String, Object> t = type(id);
        BigDecimal qty = moreThanZero(b);
        empties.lock(customer);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        BigDecimal had = held(id, customer, qty);
        // They may hand back another brand's empty of the same size: that brand is what is now in the shop.
        UUID as = b.has("broughtAs") ? UUID.fromString(b.str("broughtAs")) : id;
        if (!as.equals(id)) {
            if (!empties.sameSize(id, as)) {
                throw ApiException.bad("Only an empty of the same size can be taken back. A different size stays on their name.");
            }
            if (!empties.otherBrands() && empties.otherBrand(id, as)) {
                throw ApiException.bad("You do not accept other brands' empty cylinders. The owner can change that in Settings.");
            }
        }
        BigDecimal share = share(empties.netDeposit(id, customer), qty, had);
        BigDecimal back = b.num("deposit", null);
        if (back == null) {
            back = share;
        }
        if ("CYLINDER".equals(t.get("kind")) && back.compareTo(share) != 0) {
            throw ApiException.bad("The whole deposit goes back with a cylinder: KES " + Empties.plain(share));
        }
        if (back.signum() < 0 || back.compareTo(share) > 0) {
            throw ApiException.bad("No more than KES " + Empties.plain(share) + " of the deposit belongs to " + (qty.compareTo(BigDecimal.ONE) == 0 ? "this one" : "these"));
        }
        String serial = Empties.serial(raw.get("serial"));
        String returnedBy = b.str("returnedBy", "").trim().isEmpty() ? null : b.str("returnedBy").trim();
        List<Empties.Out> out = outstanding(id, customer);
        List<String> lentSerials = out.stream().map(o -> o.serial).filter(java.util.Objects::nonNull).toList();
        boolean different = serial != null && !lentSerials.isEmpty() && !lentSerials.contains(serial);
        UUID here = empties.here();
        UUID lentAt = null;
        for (Map.Entry<UUID, BigDecimal> f : takenFrom(out, qty, serial).entrySet()) {
            lentAt = f.getKey();
            empties.move(id, "CUSTOMER", f.getValue().negate(), "RETURNED", customer, null, null,
                    different ? "Serial differs from the one lent" : null, f.getKey(), null, serial, returnedBy);
            empties.move(as, "EMPTY", f.getValue(), "RETURNED", customer, null, null, null, here, f.getKey(), serial, returnedBy);
        }
        if (lentAt != null && !lentAt.equals(here)) {
            activity.record("EMPTIES_OTHER_PLACE", ActivityLog.NOTICE, t.get("name") + " lent at " + placeName(lentAt) + ", returned at " + placeName(here),
                    null, null, null, null, Map.of("container", id.toString()));
        }
        if (back.signum() > 0) {
            empties.giveBack(id, customer, null, back, "BACK", outMethod(b.str("method", "CASH")), b.str("reference", null), here, serial, returnedBy, null);
        }
        Map<String, Object> answer = new LinkedHashMap<>(Map.of("ok", true));
        if (different) {
            answer.put("warning", "That serial number is not the one lent (" + String.join(", ", lentSerials) + "). It was taken back and noted.");
        }
        return answer;
    }

    private String placeName(UUID place) {
        return db.value("SELECT name FROM locations WHERE id = :id", String.class, "id", place);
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
     * A container that isn't coming back. KEEP: the shop keeps their share of the deposit.
     * SELL: the customer pays what it is worth (an ordinary sale, no stock moves) and that share goes back.
     */
    @PostMapping("/lost")
    public Map<String, Object> lost(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        requireOn();
        Body b = new Body(raw);
        // A typed code is locked before any row, as everywhere that writes one.
        cashGiven.lockCodes(java.util.Collections.singletonList(b.str("reference", null)));
        UUID id = UUID.fromString(b.str("containerId"));
        UUID customer = UUID.fromString(b.str("customerId"));
        Map<String, Object> t = type(id);
        BigDecimal qty = moreThanZero(b);
        String how = b.str("how", "");
        if (!"KEEP".equals(how) && !"SELL".equals(how)) {
            throw ApiException.bad("Choose: keep the deposit, or sell them the container");
        }
        empties.lock(customer);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        BigDecimal had = held(id, customer, qty);
        List<Empties.Out> out = outstanding(id, customer);
        UUID mine = scope();
        // A manager of one branch writes off what that branch lent, nothing else.
        if (mine != null) {
            BigDecimal ours = out.stream().filter(o -> mine.equals(o.place)).map(o -> o.qty).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (qty.compareTo(ours) > 0) {
                throw ApiException.forbidden("Only the branch that lent it can write it off.");
            }
            out.removeIf(o -> !mine.equals(o.place));
        }
        BigDecimal worth = ((BigDecimal) t.get("worth")).multiply(qty);
        BigDecimal share = share(empties.netDeposit(id, customer), qty, had);
        String name = db.value("SELECT name FROM customers WHERE id = :id", String.class, "id", customer);
        UUID place = mine != null ? mine : empties.here();
        String serial = Empties.serial(raw.get("serial"));
        Map<String, Object> answer = new LinkedHashMap<>();
        if ("SELL".equals(how)) {
            if (worth.signum() <= 0) {
                throw ApiException.bad("Say what one " + t.get("name") + " is worth first");
            }
            answer.put("orderId", sell(id, (String) t.get("name"), (BigDecimal) t.get("worth"), qty, name, place, b));
            answer.put("depositBack", share);
            if (share.signum() > 0) {
                empties.giveBack(id, customer, null, share, "BACK", outMethod(b.str("method", "CASH")), b.str("reference", null), place, serial, null, null);
            }
            gaveForLost((UUID) answer.get("orderId"), worth.subtract(share).max(BigDecimal.ZERO), worth, b);
        } else if (share.signum() > 0) {
            empties.giveBack(id, customer, null, share, "KEPT", "NONE", null, place, serial, null, null);
        }
        takenFrom(out, qty, serial).forEach((from, n) ->
                empties.move(id, "CUSTOMER", n.negate(), "LOST", customer, null, ((BigDecimal) t.get("worth")).multiply(n), null, from, null, serial, null));
        activity.record("EMPTIES_LOST", ActivityLog.CONCERN, name + " lost " + Empties.plain(qty) + " × " + t.get("name") + ", worth KES "
                        + Empties.plain(worth) + ("SELL".equals(how) ? " (they paid for it)" : " (deposit kept: KES " + Empties.plain(share) + ")"),
                null, null, worth, null, Map.of("container", id.toString()));
        return answer;
    }

    /**
     * "Take KES X more" (the price less their deposit): what they handed over for it goes on the cash payment with the change.
     * The payment shows their deposit as part of what was given.
     */
    private void gaveForLost(UUID orderId, BigDecimal toTake, BigDecimal worth, Body b) {
        if (!"CASH".equalsIgnoreCase(b.str("method", "CASH")) || !b.has("given")) {
            return;
        }
        BigDecimal given = b.num("given");
        if (given.compareTo(toTake) < 0) {
            throw ApiException.bad("What the customer gave is less than the " + Empties.plain(toTake) + " to take");
        }
        BigDecimal back = given.subtract(toTake);
        if (b.has("giveBackShown") && b.num("giveBackShown").subtract(back).abs().compareTo(BigDecimal.ONE) >= 0) {
            throw ApiException.conflict("The amount to give back changed. Check it and take payment again");
        }
        db.exec("UPDATE payments SET given = :g, given_back = :b WHERE order_id = :o AND method = 'CASH' AND kind = 'PAYMENT'",
                "o", orderId, "g", given.add(worth.subtract(toTake)), "b", back);
    }

    private Object sell(UUID container, String what, BigDecimal price, BigDecimal qty, String customerName, UUID place, Body b) {
        BigDecimal tax = db.value("SELECT tax_rate FROM items WHERE container_id = :c AND container_mode = 'NEW' ORDER BY created_at LIMIT 1",
                BigDecimal.class, "c", container);
        Body order = new Body(Map.of("customerLabel", customerName == null ? "" : customerName, "locationId", place.toString(), "lines", List.of(Map.of(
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

    /**
     * A deposit given back on its own. {orderId}: only for a sale that was refunded or cancelled. {containerId,
     * customerId, amount, reason}: money without the container, which needs a manager and a reason.
     */
    @PostMapping("/deposits/back")
    public Map<String, Object> depositBack(@RequestBody Map<String, Object> raw) {
        requireOn();
        Body b = new Body(raw);
        if (b.has("orderId")) {
            UUID order = UUID.fromString(b.str("orderId"));
            String status = db.one("Order", "SELECT status FROM orders WHERE id = :id FOR UPDATE", "id", order).get("status").toString();
            // The bill, then the typed code.
            cashGiven.lockCodes(java.util.Collections.singletonList(b.str("reference", null)));
            // Only what is over: the bill now has fewer lent than the deposit was taken for.
            if (b.bool("extra", false)) {
                if (!empties.first(b)) {
                    return Map.of("ok", true);
                }
                BigDecimal went = empties.giveBackExtra(order);
                if (went.signum() == 0) {
                    throw ApiException.conflict("There is no extra deposit to give back on this bill");
                }
                return Map.of("amount", went);
            }
            if (!"REFUNDED".equals(status) && !"VOID".equals(status)) {
                throw ApiException.bad("A deposit goes back when the cylinder or bottle comes back, or when its sale is refunded or cancelled");
            }
            if (!empties.first(b)) {
                return Map.of("ok", true);
            }
            BigDecimal total = BigDecimal.ZERO;
            for (Map<String, Object> r : db.list("""
                    SELECT container_id, customer_id, sum(amount) AS amount FROM container_deposits WHERE order_id = :o
                    GROUP BY container_id, customer_id HAVING sum(amount) > 0""", "o", order)) {
                total = total.add(empties.giveBack(Empties.uuid(r.get("containerId")), Empties.uuid(r.get("customerId")), order, (BigDecimal) r.get("amount"),
                        "BACK", outMethod(b.str("method", "CASH")), b.str("reference", null), empties.here(), null, null, null));
            }
            if (total.signum() == 0) {
                throw ApiException.conflict("That deposit has already been given back");
            }
            return Map.of("amount", total);
        }
        UUID id = UUID.fromString(b.str("containerId"));
        UUID customer = UUID.fromString(b.str("customerId"));
        BigDecimal amount = b.num("amount");
        String reason = b.str("reason", "").trim();
        if (reason.isEmpty()) {
            throw ApiException.bad("Say why the money is given back without the cylinder or bottle");
        }
        String by = approvals.requireManager(b, "giving back a deposit without the cylinder or bottle");
        cashGiven.lockCodes(java.util.Collections.singletonList(b.str("reference", null)));
        empties.lock(customer);
        if (!empties.first(b)) {
            return Map.of("ok", true);
        }
        BigDecimal held = empties.netDeposit(id, customer);
        if (amount.signum() <= 0 || amount.compareTo(held) > 0) {
            throw ApiException.bad("Their deposit is KES " + Empties.plain(held) + ", so no more than that can go back");
        }
        empties.giveBack(id, customer, null, amount, "BACK", outMethod(b.str("method", "CASH")), b.str("reference", null), empties.here(), null, null,
                "without the container, " + reason + (by == null ? "" : " (allowed by " + by + ")"));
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
        UUID place = placeFor(b);
        BigDecimal have = sum(id, "EMPTY", place);
        if (counted(id, place) && qty.compareTo(have) > 0) {
            throw ApiException.conflict("You have " + Empties.plain(have.max(BigDecimal.ZERO)) + " empties counted. Count them first if that is wrong.");
        }
        Map<String, Object> po = new LinkedHashMap<>(Map.of("note", "Swapped empties for full ones",
                "lines", List.of(Map.of("itemId", item.toString(), "qty", qty, "unitCost", cost))));
        po.put("locationId", place.toString());
        if (b.has("supplierId")) {
            db.one("Supplier", "SELECT id FROM suppliers WHERE id = :id", "id", UUID.fromString(b.str("supplierId")));
            po.put("supplierId", b.str("supplierId"));
        }
        UUID purchase = Empties.uuid(purchases.create(po).get("id"));
        purchases.receive(purchase, null);
        empties.move(id, "EMPTY", qty.negate(), "SUPPLIER", null, null, null, null, place, null, null, null);
        return Map.of("purchaseId", purchase);
    }
}
