package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.notify.EmailSender;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Supply phase 2: returns weighed back at the store, cash counted by the office, gaps settled by the owner only, then the
 * release that records the cash on the orders. And "what doesn't add up".
 */
class SupplyHandinTest extends IntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;

    private static final String PNG = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";
    private static final Pattern LINK = Pattern.compile("/confirm-delivery/([A-Za-z0-9_-]{43})");

    private record Driver(String id, String token) {
    }

    private Driver rider(String owner, String name) {
        String email = "rider-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        Res add = post("/team", owner, Map.of("name", name, "email", email, "password", "password123", "role", "RIDER", "pin", "1234"));
        assertThat(add.status()).as(add.body().toString()).isEqualTo(200);
        String token = post("/auth/login", null, Map.of("email", email, "password", "password123")).body().get("token").asText();
        for (JsonNode u : get("/team", owner).body()) {
            if (email.equals(u.path("email").asText())) {
                return new Driver(u.get("id").asText(), token);
            }
        }
        throw new AssertionError("rider not listed");
    }

    private JsonNode stocked(String owner) {
        for (JsonNode i : get("/items", owner).body()) {
            if (i.path("trackStock").asBoolean(false) && i.path("onHand").asDouble() >= 30) {
                return i;
            }
        }
        throw new IllegalStateException("no stocked item");
    }

    private JsonNode order(String owner, String customerId, JsonNode item, int qty) {
        Res o = post("/orders", owner, Map.of("customerId", customerId, "lines", line(item.get("id").asText(), qty)));
        assertThat(o.status()).as(o.body().toString()).isEqualTo(200);
        return o.body();
    }

    private JsonNode onAccount(String owner, String customerId, JsonNode item, int qty) {
        JsonNode o = order(owner, customerId, item, qty);
        Res paid = post("/orders/" + o.get("id").asText() + "/pay", owner, Map.of("payments", List.of(Map.of("method", "CREDIT", "amount", o.get("total").asDouble()))));
        assertThat(paid.status()).as(paid.body().toString()).isEqualTo(200);
        assertThat(paid.at("/status").asText()).isEqualTo("CREDIT");
        return paid.body();
    }

    private JsonNode plan(String owner, Driver driver, JsonNode... orders) {
        Res r = post("/rounds", owner, Map.of("runDate", "2030-01-15", "vehicle", "KDA 123A", "driverUserId", driver.id(),
                "orderIds", java.util.Arrays.stream(orders).map(o -> o.get("id").asText()).toList()));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body();
    }

    private JsonNode loadAndAccept(String owner, String storekeeper, Driver driver, JsonNode run) {
        String id = run.get("id").asText();
        List<Map<String, Object>> load = new java.util.ArrayList<>();
        for (JsonNode l : run.get("load")) {
            load.add(Map.of("itemId", l.get("itemId").asText(), "qtyLoaded", l.get("qtyPlanned").asDouble()));
        }
        Res saved = post("/rounds/" + id + "/load", storekeeper, Map.of("lines", load));
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        Res accepted = post("/rounds/" + id + "/accept", driver.token(), Map.of("loadedAt", saved.at("/loadedAt").asText()));
        assertThat(accepted.status()).as(accepted.body().toString()).isEqualTo(200);
        return accepted.body();
    }

    /** What the client handed the driver, when more than the cash he keeps. */
    private double gave;

    @Test
    void theDriverGivesChangeAndTheOfficeGetsOnlyWhatWasKept() {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        Driver joe = rider(owner, "Joe Driver");
        String shift = post("/shifts/open", owner, Map.of("openingCash", 0)).at("/id").asText();
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode order = order(owner, cust, stocked(owner), 10);
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, order));
        String runId = run.get("id").asText();
        double total = order.get("total").asDouble();
        gave = total + 50;
        deliver(joe, run, 0, 10, 0, total);
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/count", owner, Map.of("counted", total)).status()).isEqualTo(200);
        Res done = post("/rounds/" + runId + "/release", owner, Map.of());
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        JsonNode p = get("/orders/" + order.get("id").asText(), owner).at("/payments/0");
        assertThat(p.get("amount").asDouble()).isCloseTo(total, org.assertj.core.data.Offset.offset(0.005));
        assertThat(p.get("given").asDouble()).isCloseTo(total + 50, org.assertj.core.data.Offset.offset(0.005));
        assertThat(p.get("givenBack").asDouble()).isCloseTo(50, org.assertj.core.data.Offset.offset(0.005));
        assertThat(get("/shifts/" + shift, owner).at("/expectedCash").asDouble()).isCloseTo(total, org.assertj.core.data.Offset.offset(0.005));
    }

    /** The clerk confirms stop number idx by the link, then the driver writes down his cash. */
    private void deliver(Driver joe, JsonNode run, int idx, int received, int back, double cash) {
        var box = new EmailSender.LogSender();
        itMailer.useSender(box);
        String stop = run.at("/stops/" + idx + "/id").asText();
        assertThat(post("/rounds/stops/" + stop + "/arrived", joe.token(), Map.of()).status()).isEqualTo(200);
        Matcher m = LINK.matcher(box.sent.get(box.sent.size() - 1).text());
        assertThat(m.find()).isTrue();
        String token = m.group(1);
        String lineId = get("/public/delivery/" + token, null).at("/lines/0/lineId").asText();
        Map<String, Object> l = new java.util.HashMap<>(Map.of("lineId", lineId, "qtyReceived", received, "qtySentBack", back));
        if (back > 0) {
            l.put("reason", "Wrong size");
        }
        Res done = post("/public/delivery/" + token, null, Map.of("receivedByName", "Grace", "signature", PNG, "agreed", true, "lines", List.of(l)));
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        Res c = post("/rounds/stops/" + stop + "/cash", joe.token(), gave > 0
                ? Map.of("cashCollected", cash, "given", gave, "giveBackShown", gave - cash) : Map.of("cashCollected", cash));
        assertThat(c.status()).as(c.body().toString()).isEqualTo(200);
    }

    private double movedBy(String owner, JsonNode item, String reason) {
        double sum = 0;
        for (JsonNode m : get("/stock/moves?itemId=" + item.get("id").asText(), owner).body()) {
            if (reason.equals(m.get("reason").asText())) {
                sum += m.get("qty").asDouble();
            }
        }
        return sum;
    }

    private JsonNode activity(String owner, String kind) {
        for (JsonNode e : get("/activity", owner).at("/entries")) {
            if (kind.equals(e.get("kind").asText())) {
                return e;
            }
        }
        return null;
    }

    @org.springframework.beans.factory.annotation.Value("${spring.datasource.url}")
    String dbUrl;

    private long shiftCount(String sql, String shift) {
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(dbUrl, "postgres", "");
             java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, shift);
            try (java.sql.ResultSet r = ps.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private int debts(String driverId, double amount) {
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(dbUrl, "postgres", "");
             java.sql.PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM staff_debts WHERE user_id = ?::uuid AND kind = 'SHORTAGE' AND amount = ?")) {
            ps.setString(1, driverId);
            ps.setBigDecimal(2, java.math.BigDecimal.valueOf(amount));
            try (java.sql.ResultSet r = ps.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void returnsCountSettleReleaseAndWhatDoesNotAddUp() {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        String manager = staff(owner, "MANAGER");
        String accountant = staff(owner, "ACCOUNTANT");
        String cashier = staff(owner, "CASHIER");
        Driver joe = rider(owner, "Joe Driver");
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode item = stocked(owner);

        // The setting is the owner's, and it is on for new businesses.
        assertThat(get("/rounds/settings", owner).at("/weighReturns").asBoolean()).isTrue();
        assertThat(get("/rounds/settings", manager).status()).isEqualTo(403);
        assertThat(call("PUT", "/rounds/settings", manager, Map.of("weighReturns", false)).status()).isEqualTo(403);

        JsonNode open = order(owner, cust, item, 10);
        JsonNode acct = onAccount(owner, cust, item, 10);
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, open, acct));
        String runId = run.get("id").asText();
        assertThat(run.at("/weighReturns").asBoolean()).isTrue();
        assertThat(run.at("/handinRequired").asBoolean()).isTrue();
        String unit = item.get("unit").asText();
        assertThat(unit).isNotBlank();
        assertThat(run.at("/load/0/unit").asText()).isEqualTo(unit);
        assertThat(run.at("/stops/0/lines/0/unit").asText()).isEqualTo(unit);
        assertThat(run.at("/totals/0/unit").asText()).isEqualTo(unit);

        // Stop 1 (open order): 7 received, 1 sent back, 2 missing. Stop 2 (account): 8 received, 2 sent back.
        deliver(joe, run, 0, 7, 1, 10);
        deliver(joe, run, 1, 8, 2, 6);
        assertThat(movedBy(owner, item, "DELIVERY_SENT_BACK")).as("sent back does not go into stock at confirm").isZero();
        assertThat(movedBy(owner, item, "DELIVERY_RETURNED")).isZero();
        assertThat(movedBy(owner, item, "DELIVERY_SHORT")).as("the open order's sent back and missing come off now").isEqualTo(-3);
        double balanceBefore = get("/customers/" + cust, owner).at("/balance").asDouble();
        double paidBefore = get("/orders/" + open.get("id").asText(), owner).at("/paid").asDouble();

        // Not counted yet, nothing to release. The driver cannot count, weigh, settle or release his own round.
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).at("/status").asText()).isEqualTo("BACK");
        assertThat(post("/rounds/" + runId + "/release", manager, Map.of()).status()).isEqualTo(400);
        for (String path : List.of("count", "returns", "settle", "release")) {
            assertThat(post("/rounds/" + runId + "/" + path, joe.token(), Map.of("counted", 1, "lines", List.of(), "what", "CASH", "how", "LET_GO", "amount", 1)).status())
                    .as(path).isEqualTo(403);
        }
        JsonNode driverView = get("/rounds/" + runId + "/handin", joe.token()).body();
        assertThat(driverView.at("/expectedCash").asDouble()).isEqualTo(16);
        assertThat(driverView.has("goodsGap")).isFalse();
        assertThat(driverView.at("/settlements")).isEmpty();
        assertThat(driverView.has("countedCash")).isFalse();
        JsonNode keeper = get("/rounds/" + runId + "/handin", storekeeper).body();
        assertThat(keeper.at("/returnsNeeded").asBoolean()).isTrue();
        assertThat(keeper.at("/lines/0/sentBack").asDouble()).isEqualTo(3);
        assertThat(keeper.at("/goodsGap").isNull()).isTrue();
        assertThat(keeper.at("/settlements").isNull()).isTrue();
        assertThat(keeper.at("/expectedCash").isNull()).isTrue();
        assertThat(get("/rounds/" + runId + "/handin", cashier).status()).isEqualTo(403);

        // Weigh back: not more than was sent back, once only. 3 were sent back, 2 come back.
        String itemId = item.get("id").asText();
        assertThat(post("/rounds/" + runId + "/returns", storekeeper, Map.of("lines", List.of(Map.of("itemId", itemId, "qtyReturned", 4)))).status()).isEqualTo(400);
        assertThat(post("/rounds/" + runId + "/returns", storekeeper, Map.of("lines", List.of())).status()).as("every sent-back item is weighed").isEqualTo(400);
        Res weighed = post("/rounds/" + runId + "/returns", storekeeper, Map.of("lines", List.of(Map.of("itemId", itemId, "qtyReturned", 2))));
        assertThat(weighed.status()).as(weighed.body().toString()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/returns", storekeeper, Map.of("lines", List.of(Map.of("itemId", itemId, "qtyReturned", 2)))).status()).isEqualTo(409);
        assertThat(movedBy(owner, item, "DELIVERY_RETURNED")).isEqualTo(2);
        assertThat(activity(owner, "RETURN_SHORT").get("severity").asText()).isEqualTo("CONCERN");

        JsonNode h = get("/rounds/" + runId + "/handin", owner).body();
        assertThat(h.at("/returnsNeeded").asBoolean()).isTrue();
        assertThat(h.at("/returnsDone").asBoolean()).isTrue();
        assertThat(h.at("/returnedByName").asText()).isEqualTo("STOREKEEPER person");
        assertThat(h.at("/goodsGap")).hasSize(2);
        assertThat(h.at("/goodsGap/0/kind").asText()).isEqualTo("MISSING");
        assertThat(h.at("/goodsGap/0/qty").asDouble()).isEqualTo(2);
        assertThat(h.at("/goodsGap/1/kind").asText()).isEqualTo("NOT_RETURNED");
        assertThat(h.at("/goodsGap/1/qty").asDouble()).isEqualTo(1);
        double goods = h.at("/goodsGapValue").asDouble();
        assertThat(goods).isPositive();
        assertThat(h.at("/canRelease").asBoolean()).isFalse();

        // The office counts: 12 of 16 handed in. Redone until the release. Only the office counts, never the driver.
        assertThat(post("/rounds/" + runId + "/count", cashier, Map.of("counted", 12)).status()).isEqualTo(403);
        assertThat(post("/rounds/" + runId + "/count", accountant, Map.of("counted", "abc")).status()).isEqualTo(400);
        assertThat(post("/rounds/" + runId + "/count", accountant, Map.of("counted", 15)).status()).isEqualTo(200);
        Res counted = post("/rounds/" + runId + "/count", manager, Map.of("counted", 12));
        assertThat(counted.status()).as(counted.body().toString()).isEqualTo(200);
        assertThat(counted.at("/cashGap").asDouble()).isEqualTo(4);
        assertThat(counted.at("/cashLeft").asDouble()).isEqualTo(4);
        assertThat(counted.at("/countedByName").asText()).isEqualTo("MANAGER person");
        assertThat(activity(owner, "CASH_SHORT").get("summary").asText()).contains("Joe Driver");

        // A gap left means no release. Only the owner settles.
        assertThat(post("/rounds/" + runId + "/release", manager, Map.of()).status()).isEqualTo(400);
        Map<String, Object> wage = Map.of("what", "CASH", "how", "WAGE", "amount", 1.5);
        assertThat(post("/rounds/" + runId + "/settle", manager, wage).status()).isEqualTo(403);
        assertThat(post("/rounds/" + runId + "/settle", accountant, wage).status()).isEqualTo(403);
        assertThat(post("/rounds/" + runId + "/settle", owner, Map.of("what", "CASH", "how", "LET_GO", "amount", 1)).status()).as("a reason is needed").isEqualTo(400);
        assertThat(post("/rounds/" + runId + "/settle", owner, Map.of("what", "CASH", "how", "WAGE", "amount", 4.5)).status()).as("more than is left").isEqualTo(400);
        assertThat(post("/rounds/" + runId + "/settle", owner, Map.of("what", "CASH", "how", "WAGE", "amount", 0)).status()).isEqualTo(400);
        Res w = post("/rounds/" + runId + "/settle", owner, wage);
        assertThat(w.status()).as(w.body().toString()).isEqualTo(200);
        assertThat(debts(joe.id(), 1.5)).as("a row in the staff debts book").isEqualTo(1);
        assertThat(post("/rounds/" + runId + "/count", manager, Map.of("counted", 14)).status()).as("no recount once a cash gap is settled").isEqualTo(409);
        Res paidNow = post("/rounds/" + runId + "/settle", owner, Map.of("what", "CASH", "how", "PAID_NOW", "amount", 2.5, "reference", "QKL123XYZ"));
        assertThat(paidNow.status()).as(paidNow.body().toString()).isEqualTo(200);
        assertThat(paidNow.at("/cashLeft").asDouble()).isZero();
        assertThat(paidNow.at("/settlements")).hasSize(2);
        assertThat(paidNow.at("/settlements/1/reference").asText()).isEqualTo("QKL123XYZ");
        assertThat(paidNow.at("/settlements/1/byName").asText()).isNotBlank();
        // Goods: let go, with a reason.
        assertThat(post("/rounds/" + runId + "/settle", owner, Map.of("what", "GOODS", "how", "LET_GO", "amount", goods)).status()).isEqualTo(400);
        Res let = post("/rounds/" + runId + "/settle", owner, Map.of("what", "GOODS", "how", "LET_GO", "amount", goods, "reason", "Spoiled on the road"));
        assertThat(let.status()).as(let.body().toString()).isEqualTo(200);
        assertThat(let.at("/goodsLeft").asDouble()).isZero();
        assertThat(let.at("/canRelease").asBoolean()).isTrue();
        assertThat(activity(owner, "GAP_LET_GO").get("severity").asText()).isEqualTo("CONCERN");

        // The cash goes into the releaser's till, so it must be open.
        Res noTill = post("/rounds/" + runId + "/release", manager, Map.of());
        assertThat(noTill.status()).isEqualTo(409);
        assertThat(noTill.at("/message").asText()).isEqualTo("Open your till first, the cash goes into it.");
        assertThat(get("/rounds/" + runId, owner).at("/status").asText()).isEqualTo("BACK");
        assertThat(post("/shifts/open", manager, Map.of("openingCash", 0)).status()).isEqualTo(200);
        Res released = post("/rounds/" + runId + "/release", manager, Map.of());
        assertThat(released.status()).as(released.body().toString()).isEqualTo(200);
        assertThat(released.at("/status").asText()).isEqualTo("CLOSED");
        assertThat(released.at("/releasedByName").asText()).isEqualTo("MANAGER person");
        assertThat(post("/rounds/" + runId + "/release", manager, Map.of()).status()).as("once only").isEqualTo(409);
        assertThat(activity(owner, "ROUND_RELEASED")).isNotNull();

        // The cash is now on the orders: on the open order as a payment, on the account order through the customer's account.
        assertThat(get("/orders/" + open.get("id").asText(), owner).at("/paid").asDouble()).isEqualTo(paidBefore + 10);
        assertThat(get("/customers/" + cust, owner).at("/balance").asDouble()).isCloseTo(balanceBefore - 6, org.assertj.core.data.Offset.offset(0.005));
        boolean payment = false;
        for (JsonNode l : get("/customers/" + cust + "/statement", owner).at("/lines")) {
            payment |= "PAYMENT".equals(l.get("kind").asText());
        }
        assertThat(payment).isTrue();
        // Split by where the money is: B was 6: 2 cash in the drawer, 2.5 by M-Pesa with the code, 1.5 from his wage.
        JsonNode paid = get("/orders/" + acct.get("id").asText(), owner).at("/payments");
        double cashB = 0, mpesaB = 0, wageB = 0;
        String mpesaRef = "";
        for (JsonNode pm : paid) {
            if ("CASH".equals(pm.get("method").asText())) {
                cashB += pm.get("amount").asDouble();
            } else if ("MPESA".equals(pm.get("method").asText())) {
                mpesaB += pm.get("amount").asDouble();
                mpesaRef = pm.get("reference").asText();
            } else if ("WAITER".equals(pm.get("method").asText())) {
                wageB += pm.get("amount").asDouble();
            }
        }
        assertThat(cashB).isEqualTo(2);
        assertThat(mpesaB).isEqualTo(2.5);
        assertThat(mpesaRef).isEqualTo("QKL123XYZ");
        assertThat(wageB).isEqualTo(1.5);
        assertThat(activity(owner, "ROUND_CASH_UNAPPLIED")).isNull();
        // The client paid the driver cash: the account statement says cash for the wage part too, never "waiter" or "let go".
        int cashLines = 0;
        for (JsonNode l : get("/customers/" + cust + "/statement", owner).at("/lines")) {
            if ("PAYMENT".equals(l.get("kind").asText())) {
                String what = l.get("what").asText().toLowerCase();
                assertThat(what).doesNotContain("waiter").doesNotContain("let_go").doesNotContain("let go");
                if (what.contains("cash")) {
                    cashLines++;
                }
            }
        }
        assertThat(cashLines).isEqualTo(2);
        assertThat(get("/rounds/mine", joe.token()).at("/0/status").asText()).isEqualTo("CLOSED");
        assertThat(get("/rounds/mine", joe.token()).at("/0/handinRequired").asBoolean()).isTrue();
        assertThat(get("/rounds/" + runId + "/handin", joe.token()).at("/settlements/0/how").asText()).isEqualTo("WAGE");
        assertThat(get("/rounds/" + runId + "/handin", joe.token()).at("/releasedByName").asText()).isEqualTo("MANAGER person");

        // What doesn't add up: the chain, the gaps and the people.
        Res g = get("/gaps?from=2030-01-15&to=2030-01-15", accountant);
        assertThat(g.status()).as(g.body().toString()).isEqualTo(200);
        assertThat(get("/gaps", cashier).status()).isEqualTo(403);
        assertThat(get("/gaps", storekeeper).status()).isEqualTo(403);
        JsonNode it = g.at("/items/0");
        assertThat(it.at("/itemId").asText()).isEqualTo(itemId);
        assertThat(it.at("/steps/0/step").asText()).isEqualTo("LOADED");
        assertThat(it.at("/steps/0/qty").asDouble()).isEqualTo(20);
        assertThat(it.at("/steps/0/who").asText()).isEqualTo("STOREKEEPER person");
        assertThat(it.at("/steps/1/step").asText()).isEqualTo("ACCEPTED");
        assertThat(it.at("/steps/1/who").asText()).isEqualTo("Joe Driver");
        assertThat(it.at("/steps/2/step").asText()).isEqualTo("DELIVERED");
        assertThat(it.at("/steps/2/qty").asDouble()).isEqualTo(15);
        assertThat(it.at("/steps/3/step").asText()).isEqualTo("SENT_BACK");
        assertThat(it.at("/steps/3/qty").asDouble()).isEqualTo(3);
        assertThat(it.at("/unit").asText()).isEqualTo(unit);
        assertThat(it.at("/steps/2/who").asText()).as("only clerks whose stop had the item").isEqualTo("Grace");
        assertThat(it.at("/steps/3/who").asText()).isEqualTo("Grace");
        assertThat(it.at("/steps/4/step").asText()).isEqualTo("RETURNED");
        assertThat(it.at("/steps/4/qty").asDouble()).isEqualTo(2);
        assertThat(it.at("/gaps")).hasSize(2);
        assertThat(it.at("/gaps/0/who").asText()).isEqualTo("Joe Driver");
        assertThat(it.at("/gaps/0/roundId").asText()).isEqualTo(runId);
        assertThat(g.at("/cash/0/gap").asDouble()).isEqualTo(4);
        assertThat(g.at("/cash/0/settled").asDouble()).isEqualTo(4);
        assertThat(g.at("/people/0/name").asText()).isEqualTo("Joe Driver");
        assertThat(g.at("/people/0/gapsCount").asInt()).isEqualTo(3);
        assertThat(g.at("/people/0/letGoValue").asDouble()).isEqualTo(goods);
        assertThat(g.at("/people/0/settledValue").asDouble()).isEqualTo(4);

        assertThat(get("/gaps?from=2030-01-01&to=2030-06-01", owner).status()).as("92 days at most").isEqualTo(400);

        // Another business sees none of it.
        String other = token(signup("wholesale"));
        assertThat(get("/gaps?from=2030-01-15&to=2030-01-15", other).at("/items")).isEmpty();
        assertThat(get("/gaps?from=2030-01-15&to=2030-01-15", other).at("/people")).isEmpty();
        assertThat(get("/rounds/" + runId + "/handin", other).status()).isEqualTo(404);
        assertThat(post("/rounds/" + runId + "/count", other, Map.of("counted", 1)).status()).isEqualTo(404);
    }

    @Test
    void anAccountOrderIsPaidOnAccountEvenWhenTheOwnerTurnsWeighingOffAndOldRoundsKeepTheOldWay() {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        Driver joe = rider(owner, "Joe Driver");
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode item = stocked(owner);

        // A round made while weighing is off (and any round from before this change) puts sent-back goods into stock at confirm.
        assertThat(call("PUT", "/rounds/settings", owner, Map.of("weighReturns", false)).at("/weighReturns").asBoolean()).isFalse();
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, onAccount(owner, cust, item, 10)));
        String runId = run.get("id").asText();
        assertThat(run.at("/weighReturns").asBoolean()).isFalse();
        // Turning it back on later does not change this round.
        assertThat(call("PUT", "/rounds/settings", owner, Map.of("weighReturns", true)).status()).isEqualTo(200);
        deliver(joe, run, 0, 6, 3, 4);
        assertThat(movedBy(owner, item, "DELIVERY_SENT_BACK")).isEqualTo(3);
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/returns", storekeeper, Map.of("lines", List.of(Map.of("itemId", item.get("id").asText(), "qtyReturned", 3)))).status()).isEqualTo(400);
        JsonNode h = get("/rounds/" + runId + "/handin", owner).body();
        assertThat(h.at("/returnsNeeded").asBoolean()).isFalse();
        assertThat(h.at("/goodsGap/0/kind").asText()).isEqualTo("MISSING");
        assertThat(h.at("/goodsGap/0/qty").asDouble()).isEqualTo(1);
        // No returns step on this round; release still needs the count and the settled gap.
        assertThat(post("/rounds/" + runId + "/count", owner, Map.of("counted", 4)).at("/cashLeft").asDouble()).isZero();
        assertThat(post("/rounds/" + runId + "/release", owner, Map.of()).status()).as("the missing goods are not settled").isEqualTo(400);
        assertThat(post("/rounds/" + runId + "/settle", owner, Map.of("what", "GOODS", "how", "LET_GO", "amount", h.at("/goodsLeft").asDouble(), "reason", "Broken")).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/release", owner, Map.of()).at("/status").asText()).isEqualTo("CLOSED");
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).status()).as("a released round cannot be closed again").isEqualTo(409);
    }

    @Test
    void aRoundFromBeforeTheHandinIsFinishedWhenBackWithNothingToCountOrRelease() throws Exception {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        Driver joe = rider(owner, "Joe Driver");
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, order(owner, cust, stocked(owner), 10)));
        String runId = run.get("id").asText();
        deliver(joe, run, 0, 10, 0, 5);
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(dbUrl, "postgres", "");
             java.sql.PreparedStatement ps = c.prepareStatement("UPDATE delivery_runs SET handin_required = false WHERE id = ?::uuid")) {
            ps.setString(1, runId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        Res back = post("/rounds/" + runId + "/back", owner, Map.of());
        assertThat(back.status()).isEqualTo(200);
        assertThat(back.at("/status").asText()).isEqualTo("CLOSED");
        assertThat(get("/rounds/" + runId, owner).at("/status").asText()).isEqualTo("CLOSED");
        assertThat(get("/rounds?date=2030-01-15", owner).at("/0/status").asText()).isEqualTo("CLOSED");
        assertThat(get("/rounds/mine", joe.token()).body()).isEmpty();
        assertThat(post("/rounds/" + runId + "/count", owner, Map.of("counted", 5)).status()).isEqualTo(409);
        assertThat(post("/rounds/" + runId + "/release", owner, Map.of()).status()).isEqualTo(409);
        assertThat(get("/orders/" + run.at("/stops/0/orderId").asText(), owner).at("/paid").asDouble()).isZero();
        assertThat(get("/gaps?from=2030-01-15&to=2030-01-15", owner).at("/cash")).isEmpty();
    }

    @Test
    void aGapThatCannotBeValuedBlocksTheReleaseUntilThePriceIsSet() throws Exception {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        Driver joe = rider(owner, "Joe Driver");
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode item = stocked(owner);
        JsonNode order = order(owner, cust, item, 10);
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, order));
        String runId = run.get("id").asText();
        deliver(joe, run, 0, 7, 0, 5);
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/count", owner, Map.of("counted", 5)).status()).isEqualTo(200);
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(dbUrl, "postgres", "")) {
            try (java.sql.PreparedStatement ps = c.prepareStatement("UPDATE order_lines SET unit_price = 0 WHERE order_id = ?::uuid")) {
                ps.setString(1, order.get("id").asText());
                ps.executeUpdate();
            }
            try (java.sql.PreparedStatement ps = c.prepareStatement("UPDATE items SET price = 0 WHERE id = ?::uuid")) {
                ps.setString(1, item.get("id").asText());
                ps.executeUpdate();
            }
        }
        assertThat(get("/rounds/" + runId + "/handin", owner).at("/canRelease").asBoolean()).isFalse();
        Res no = post("/rounds/" + runId + "/release", owner, Map.of());
        assertThat(no.status()).isEqualTo(400);
        assertThat(no.at("/message").asText()).startsWith("Set a price for ").endsWith(" so the gap can be valued.");
    }

    @Test
    void cashAboveWhatTheOrderNeedsIsWrittenDownAndNotPutOnIt() {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        Driver joe = rider(owner, "Joe Driver");
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode order = order(owner, cust, stocked(owner), 10);
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, order));
        String runId = run.get("id").asText();
        double total = order.get("total").asDouble();
        deliver(joe, run, 0, 10, 0, total + 50);
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/count", owner, Map.of("counted", total + 50)).status()).isEqualTo(200);
        Res done = post("/rounds/" + runId + "/release", owner, Map.of());
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        assertThat(get("/orders/" + order.get("id").asText(), owner).at("/paid").asDouble()).isCloseTo(total, org.assertj.core.data.Offset.offset(0.005));
        JsonNode e = activity(owner, "ROUND_CASH_UNAPPLIED");
        assertThat(e).isNotNull();
        assertThat(e.get("severity").asText()).isEqualTo("CONCERN");
    }

    @Test
    void moneyPaidForMissingGoodsReachesTheReleasersTillAsCashInNotASale() {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        Driver joe = rider(owner, "Joe Driver");
        String shift = post("/shifts/open", owner, Map.of("openingCash", 0)).at("/id").asText();
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, order(owner, cust, stocked(owner), 10)));
        String runId = run.get("id").asText();
        deliver(joe, run, 0, 7, 0, 5);
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/count", owner, Map.of("counted", 5)).status()).isEqualTo(200);
        double goods = get("/rounds/" + runId + "/handin", owner).at("/goodsLeft").asDouble();
        assertThat(goods).isPositive();
        Res paid = post("/rounds/" + runId + "/settle", owner, Map.of("what", "GOODS", "how", "PAID_NOW", "amount", goods));
        assertThat(paid.status()).as(paid.body().toString()).isEqualTo(200);
        long ordersBefore = shiftCount("SELECT count(*) FROM orders WHERE shift_id = ?::uuid", shift);
        long queueBefore = shiftCount("SELECT count(*) FROM etims_queue q JOIN orders o ON o.id = q.order_id WHERE o.shift_id = ?::uuid", shift);
        assertThat(post("/rounds/" + runId + "/release", owner, Map.of()).status()).isEqualTo(200);
        // The drawer holds the 5 from the client and what the driver paid for the goods, and the till says the same.
        JsonNode till = get("/shifts/" + shift, owner).body();
        assertThat(till.at("/expectedCash").asDouble()).isCloseTo(5 + goods, org.assertj.core.data.Offset.offset(0.01));
        assertThat(till.at("/cashIn/0/label").asText()).startsWith("Cash in: Missing goods paid by Joe Driver, round 2030-01-15");
        // Not a sale: no new order, nothing queued for KRA, and the takings are only the 5.
        assertThat(shiftCount("SELECT count(*) FROM orders WHERE shift_id = ?::uuid", shift)).isEqualTo(ordersBefore);
        assertThat(shiftCount("SELECT count(*) FROM etims_queue q JOIN orders o ON o.id = q.order_id WHERE o.shift_id = ?::uuid", shift)).isEqualTo(queueBefore);
        assertThat(till.at("/sales").asDouble()).isEqualTo(5);
    }

    @Test
    void cashAboveWhatAnOrderNeedsIsNotChargedToTheDriversWageOnTheNextStop() {
        JsonNode s = signup("wholesale");
        String owner = token(s);
        String storekeeper = staff(owner, "STOREKEEPER");
        Driver joe = rider(owner, "Joe Driver");
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String cust = post("/customers", owner, Map.of("name", "Hotel Savanna", "email", "stores@savanna.test", "creditLimit", 10000000)).at("/id").asText();
        JsonNode item = stocked(owner);
        JsonNode a = order(owner, cust, item, 10);
        JsonNode b = order(owner, cust, item, 10);
        JsonNode run = loadAndAccept(owner, storekeeper, joe, plan(owner, joe, a, b));
        String runId = run.get("id").asText();
        double totalA = a.get("total").asDouble();
        deliver(joe, run, 0, 10, 0, totalA + 50);
        deliver(joe, run, 1, 10, 0, 6);
        assertThat(post("/rounds/" + runId + "/back", owner, Map.of()).status()).isEqualTo(200);
        double expected = totalA + 56;
        assertThat(post("/rounds/" + runId + "/count", owner, Map.of("counted", expected - 20)).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/settle", owner, Map.of("what", "CASH", "how", "WAGE", "amount", 20)).status()).isEqualTo(200);
        assertThat(post("/rounds/" + runId + "/release", owner, Map.of()).status()).isEqualTo(200);
        for (JsonNode o : List.of(a, b)) {
            for (JsonNode pm : get("/orders/" + o.get("id").asText(), owner).at("/payments")) {
                assertThat(pm.get("method").asText()).isEqualTo("CASH");
            }
        }
        assertThat(get("/orders/" + a.get("id").asText(), owner).at("/paid").asDouble()).isCloseTo(totalA, org.assertj.core.data.Offset.offset(0.005));
        assertThat(get("/orders/" + b.get("id").asText(), owner).at("/paid").asDouble()).isEqualTo(6);
        assertThat(activity(owner, "ROUND_CASH_UNAPPLIED").get("amount").asDouble()).isEqualTo(50);
    }
}
