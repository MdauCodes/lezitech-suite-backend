package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Empties and loans: cylinders and bottles in, out and with customers, and the deposits that are never sales. */
class EmptiesTest extends IntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    private String owner;
    private String slug;
    private String shift;

    private void shop() {
        String email = "empties-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        Res r = post("/auth/signup", null, Map.of("businessName", "Empties " + email.substring(8, 14), "sector", "retail", "subSector", "gas-water",
                "name", "Owner", "email", email, "password", "password123", "withSamples", true,
                "setupAnswers", Map.of("water", true, "gas", true, "oil", false)));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        owner = token(r.body());
        slug = r.at("/tenant/slug").asText();
        shift = post("/shifts/open", owner, Map.of("openingCash", 1000)).at("/id").asText();
    }

    private String id(String name) {
        return item(owner, name).get("id").asText();
    }

    private String type(String name) {
        for (JsonNode t : get("/empties", owner).at("/types")) {
            if (t.get("name").asText().equals(name)) {
                return t.get("id").asText();
            }
        }
        throw new IllegalStateException("No container " + name);
    }

    private JsonNode typeRow(String name) {
        for (JsonNode t : get("/empties", owner).at("/types")) {
            if (t.get("name").asText().equals(name)) {
                return t;
            }
        }
        throw new IllegalStateException("No container " + name);
    }

    private static final Map<String, Object> JANE = Map.of("name", "Jane Wanjiku", "phone", "0712 345 678");

    private Map<String, Object> sale(int qty, int brought, int lent, int deposit, String method, int cash) {
        String refill = id("6kg gas refill");
        Map<String, Object> empties = new HashMap<>();
        empties.put("customer", JANE);
        empties.put("lines", List.of(Map.of("itemId", refill, "brought", brought, "lent", lent)));
        if (deposit > 0) {
            empties.put("deposits", List.of(Map.of("containerId", type("6kg cylinder"), "amount", deposit, "method", method, "reference", "QWE123")));
        }
        return new HashMap<>(Map.of("lines", line(refill, qty), "empties", empties, "payments", List.of(Map.of("method", "CASH", "amount", cash))));
    }

    private JsonNode ok(Res r) {
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body();
    }

    private BigDecimal num(JsonNode n) {
        return n.decimalValue();
    }

    private JsonNode till() {
        return ok(get("/shifts/" + shift, owner));
    }

    private JsonNode person() {
        return ok(get("/empties", owner)).at("/people/0");
    }

    private String figures() {
        JsonNode pnl = get("/reports/profit-loss", owner).body();
        JsonNode customers = get("/customers", owner).body();
        List<String> balances = new ArrayList<>();
        customers.forEach(c -> balances.add(c.get("balance").asText() + "/" + c.path("loyaltyPoints").asText("0")));
        return get("/reports/sales", owner).body().toString() + get("/reports/tax", owner).body() + pnl + balances;
    }

    /** Refunding a sale whose cylinder already came back must not take a later loan off that customer. */
    @Test
    void refundingAReturnedLoanLeavesALaterLoanAlone() {
        shop();
        String six = type("6kg cylinder");
        String a = ok(post("/orders", owner, sale(1, 0, 1, 0, "CASH", 1500))).get("id").asText();
        ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1)));
        String b = ok(post("/orders", owner, sale(1, 0, 1, 0, "CASH", 1500))).get("id").asText();
        ok(post("/orders/" + a + "/refund", owner, Map.of("reason", "Wrong")));
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isEqualByComparingTo("1");
        ok(post("/orders/" + b + "/refund", owner, Map.of("reason", "Wrong")));
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isZero();

        // Both lent, one brought back, then each refunded in turn: the one brought back counts against the older sale.
        String c = ok(post("/orders", owner, sale(1, 0, 1, 0, "CASH", 1500))).get("id").asText();
        String d = ok(post("/orders", owner, sale(1, 0, 1, 0, "CASH", 1500))).get("id").asText();
        ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1)));
        ok(post("/orders/" + c + "/refund", owner, Map.of("reason", "Wrong")));
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isEqualByComparingTo("1");
        ok(post("/orders/" + d + "/refund", owner, Map.of("reason", "Wrong")));
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isZero();
    }

    @Test
    void aNewRefillShopStartsLinkedAndUncounted() {
        shop();
        assertThat(item(owner, "20L water refill").get("containerMode").asText()).isEqualTo("WAIT");
        assertThat(get("/empties", owner).at("/types")).hasSize(5);
        assertThat(item(owner, "6kg gas refill").get("containerMode").asText()).isEqualTo("SWAP");
        assertThat(item(owner, "New 6kg cylinder with gas").get("containerMode").asText()).isEqualTo("NEW");
        JsonNode six = typeRow("6kg cylinder");
        assertThat(six.get("empty").isNull()).isTrue();
        assertThat(six.get("withCustomers").isNull()).isTrue();
        assertThat(six.get("total").isNull()).isTrue();
        assertThat(num(six.get("full"))).isEqualByComparingTo("38");
        // A water refill is filled while they wait: no question, no move.
        ok(post("/orders", owner, Map.of("lines", line(id("20L water refill"), 2), "payments", List.of(Map.of("method", "CASH", "amount", 300)))));
        assertThat(typeRow("20L bottle").get("withCustomers").isNull()).isTrue();
    }

    @Test
    void aSplitSaleWithACashDepositTouchesOnlyTheTill() {
        shop();
        // 3 refills: 2 brought an empty, 1 lent with a 1,500 deposit.
        JsonNode sold = ok(post("/orders", owner, sale(3, 2, 1, 1500, "CASH", 5000)));
        assertThat(num(sold.get("total"))).isEqualByComparingTo("4500");
        assertThat(num(sold.get("paid"))).isEqualByComparingTo("4500");
        assertThat(num(sold.get("change"))).isEqualByComparingTo("500");
        assertThat(sold.get("payments")).hasSize(1);
        assertThat(sold.get("lines")).hasSize(1);
        assertThat(num(sold.get("depositHeld"))).isEqualByComparingTo("1500");
        JsonNode t = till();
        assertThat(num(t.get("expectedCash"))).isEqualByComparingTo("7000");
        assertThat(num(t.get("sales"))).isEqualByComparingTo("4500");
        assertThat(num(t.get("depositsTaken"))).isEqualByComparingTo("1500");
        assertThat(num(t.get("depositsBack"))).isEqualByComparingTo("0");
        JsonNode jane = person();
        assertThat(jane.get("name").asText()).isEqualTo("Jane Wanjiku");
        assertThat(num(jane.get("qty"))).isEqualByComparingTo("1");
        assertThat(num(jane.get("depositHeld"))).isEqualByComparingTo("1500");
        assertThat(jane.get("since").isNull()).isFalse();
        JsonNode night = get("/night/" + get("/night", owner).at("/today").asText(), owner).body();
        assertThat(num(night.at("/tills/0/expectedCash"))).isEqualByComparingTo("7000");

        // The same sale without any empties question gives the same sales, VAT and profit: compare before and after giving it back.
        String before = figures();
        ok(post("/empties/return", owner, Map.of("containerId", type("6kg cylinder"), "customerId", jane.get("customerId").asText(),
                "qty", 1, "deposit", 1500, "method", "CASH", "key", "r1")));
        assertThat(figures()).isEqualTo(before);
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("5500");
        assertThat(num(till().get("depositsBack"))).isEqualByComparingTo("1500");
        assertThat(ok(get("/empties", owner)).at("/people")).isEmpty();
        // A second tap does nothing more; a new press finds nothing to take back.
        ok(post("/empties/return", owner, Map.of("containerId", type("6kg cylinder"), "customerId", jane.get("customerId").asText(),
                "qty", 1, "deposit", 1500, "method", "CASH", "key", "r1")));
        assertThat(post("/empties/return", owner, Map.of("containerId", type("6kg cylinder"), "customerId", jane.get("customerId").asText(),
                "qty", 1, "key", "r2")).status()).isEqualTo(409);
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("5500");
    }

    @Test
    void depositsNeverChangeSalesTaxProfitBalancesOrPoints() {
        shop();
        ok(post("/orders", owner, sale(1, 0, 0, 0, "CASH", 1500)));
        JsonNode plain = get("/reports/profit-loss", owner).body();
        String taxBefore = get("/reports/tax", owner).body().get("totals").toString();
        shop();
        ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500)));
        JsonNode with = get("/reports/profit-loss", owner).body();
        assertThat(with.toString()).isEqualTo(plain.toString());
        assertThat(get("/reports/tax", owner).body().get("totals").toString()).isEqualTo(taxBefore);
        ok(get("/customers", owner)).forEach(c -> {
            assertThat(num(c.get("balance"))).isZero();
            assertThat(c.path("loyaltyPoints").asDouble(0)).isZero();
        });
    }

    @Test
    void anUnansweredQuestionIsNotAskedAndTheSaleGoesThrough() {
        shop();
        String refill = id("6kg gas refill");
        // An older till sends nothing; nonsense and a loan with no name are left unanswered too.
        ok(post("/orders", owner, Map.of("lines", line(refill, 1), "payments", List.of(Map.of("method", "CASH", "amount", 1500)))));
        ok(post("/orders", owner, Map.of("lines", line(refill, 1), "payments", List.of(Map.of("method", "CASH", "amount", 1500)),
                "empties", Map.of("lines", List.of(Map.of("itemId", "nonsense", "brought", "x"), Map.of("itemId", refill, "lent", 1)),
                        "deposits", "no"))));
        assertThat(jdbcCount("NOT_ASKED")).isEqualByComparingTo("2");
        assertThat(typeRow("6kg cylinder").get("empty").isNull()).isTrue();
        assertThat(ok(get("/empties", owner)).at("/people")).isEmpty();
    }

    /** Quantities of this business's moves with a reason; the test reads as the database owner is not available, so through the fence. */
    private BigDecimal jdbcCount(String reason) {
        String tenant = ok(get("/auth/me", owner)).at("/tenant/id").asText();
        return new org.springframework.transaction.support.TransactionTemplate(txm).execute(s -> {
            jdbc.queryForObject("SELECT set_config('app.tenant', ?, true)", String.class, tenant);
            return jdbc.queryForObject("SELECT coalesce(sum(qty), 0) FROM container_moves WHERE reason = ?", BigDecimal.class, reason);
        });
    }

    @Autowired
    org.springframework.transaction.PlatformTransactionManager txm;

    @Test
    void aSavedBillAsksOnceWhenPaidAndAnOfflineSaleIsSavedExactlyOnce() {
        shop();
        String at = Instant.now().minus(3, ChronoUnit.DAYS).toString();
        Map<String, Object> body = sale(2, 1, 1, 500, "CASH", 3000);
        body.put("idempotencyKey", "off-1");
        body.put("offlineAt", at);
        String first = ok(post("/orders", owner, body)).get("id").asText();
        assertThat(ok(post("/orders", owner, body)).get("id").asText()).isEqualTo(first);
        assertThat(num(person().get("qty"))).isEqualByComparingTo("1");
        assertThat(num(person().get("depositHeld"))).isEqualByComparingTo("500");
        assertThat(Instant.parse(person().get("since").asText())).isBefore(Instant.now().minus(2, ChronoUnit.DAYS));
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("4500");

        // Held first, paid later with the answers.
        String refill = id("6kg gas refill");
        String held = ok(post("/orders", owner, Map.of("lines", line(refill, 1)))).get("id").asText();
        ok(post("/orders/" + held + "/pay", owner, Map.of("payments", List.of(Map.of("method", "CASH", "amount", 1500)),
                "empties", Map.of("lines", List.of(Map.of("itemId", refill, "brought", 1))))));
        assertThat(jdbcCount("SALE_BROUGHT")).isEqualByComparingTo("2");
    }

    @Test
    void aRefundPutsContainersBackWhetherOrNotTheyCameBackAndOffersTheDeposit() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 10)));
        JsonNode a = ok(post("/orders", owner, sale(2, 1, 1, 1500, "CASH", 3000)));
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("11");
        ok(post("/orders/" + a.get("id").asText() + "/refund", owner, Map.of("reason", "Wrong size")));
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("10");
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isZero();
        // Offered, not taken: still held until the cashier gives it back.
        assertThat(num(ok(get("/orders/" + a.get("id").asText(), owner)).get("depositHeld"))).isEqualByComparingTo("1500");
        ok(post("/empties/deposits/back", owner, Map.of("orderId", a.get("id").asText(), "method", "CASH")));
        assertThat(post("/empties/deposits/back", owner, Map.of("orderId", a.get("id").asText(), "method", "CASH")).status()).isEqualTo(409);
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("1000");

        // Lend, bring back, then refund: nothing is counted twice.
        JsonNode b = ok(post("/orders", owner, sale(1, 0, 1, 0, "CASH", 1500)));
        ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1)));
        ok(post("/orders/" + b.get("id").asText() + "/refund", owner, Map.of("reason", "Leak")));
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("10");
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isZero();
    }

    @Test
    void afterTheLastOneComesBackAnUncountedTypeShowsNoneWithCustomers() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/orders", owner, sale(1, 0, 1, 0, "CASH", 1500)));
        ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1)));
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isZero();
        assertThat(typeRow("6kg cylinder").get("empty").isNull()).isTrue();
    }

    // ---------------- the law and the owner's rules ----------------

    private Res lend(String who, int deposit, Map<String, Object> extra) {
        Map<String, Object> body = sale(1, 0, 1, deposit, "CASH", 1500);
        body.putAll(extra);
        return post("/orders", who, body);
    }

    @Test
    void cylinderDepositsStayWithinTheLegalLimit() {
        shop();
        String six = type("6kg cylinder");
        assertThat(num(typeRow("6kg cylinder").get("deposit"))).isEqualByComparingTo("1500");
        assertThat(num(typeRow("13kg cylinder").get("deposit"))).isEqualByComparingTo("2000");
        assertThat(num(typeRow("6kg cylinder").get("maxDeposit"))).isEqualByComparingTo("1500");
        assertThat(typeRow("20L bottle").get("maxDeposit").isNull()).isTrue();
        String say = "The most a 6kg cylinder deposit can be is KES 1,500 (EPRA rule)";
        Res refused = lend(owner, 1501, Map.of());
        assertThat(refused.status()).isEqualTo(400);
        assertThat(refused.body().toString()).contains(say);
        assertThat(num(till().get("depositsTaken"))).isZero();
        assertThat(ok(get("/empties", owner)).at("/people")).isEmpty();
        assertThat(call("PUT", "/empties/types/" + six, owner, Map.of("kind", "CYLINDER", "size", 6, "deposit", 1600)).body().toString()).contains(say);
        assertThat(num(ok(post("/empties/types", owner, Map.of("kind", "CYLINDER", "size", 50, "deposit", 9000))).get("id") == null ? null : typeRow("50kg cylinder").get("deposit")))
                .isEqualByComparingTo("9000");
        // Rung up without internet: the money is already taken, so it is kept and noted.
        ok(lend(owner, 1800, Map.of("offlineAt", java.time.Instant.now().minusSeconds(60).toString())));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1800");
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_OVER_LIMIT");
    }

    @Test
    void serialNumbersAreKeptAndADifferentOneWarnsOnly() {
        shop();
        String refill = id("6kg gas refill");
        String six = type("6kg cylinder");
        JsonNode sold = ok(post("/orders", owner, Map.of("lines", line(refill, 1), "payments", List.of(Map.of("method", "CASH", "amount", 1500)),
                "empties", Map.of("customer", JANE, "lines", List.of(Map.of("itemId", refill, "lent", 1, "serial", " kg-001 "))))));
        assertThat(sold.at("/lines/0/emptiesSerial").asText()).isEqualTo("KG-001");
        assertThat(person().at("/serials/0").asText()).isEqualTo("KG-001");
        JsonNode back = ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(),
                "qty", 1, "serial", "KG-999", "returnedBy", "Her son Brian")));
        assertThat(back.get("warning").asText()).contains("KG-001");
        assertThat(ok(get("/empties", owner)).at("/people")).isEmpty();
        assertThat(text("SELECT returned_by || ' ' || serial FROM container_moves WHERE reason = 'RETURNED' AND place = 'EMPTY'")).isEqualTo("Her son Brian KG-999");
    }

    @Test
    void aSerialBelongsToOneCylinderNotToAllThatWereLent() {
        shop();
        String refill = id("6kg gas refill");
        String six = type("6kg cylinder");
        ok(post("/orders", owner, Map.of("lines", line(refill, 2), "payments", List.of(Map.of("method", "CASH", "amount", 3000)),
                "empties", Map.of("customer", JANE, "lines", List.of(Map.of("itemId", refill, "lent", 2, "serial", "KG-001"))))));
        Map<String, Object> one = Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1, "serial", "KG-001");
        assertThat(ok(post("/empties/return", owner, one)).has("warning")).isFalse();
        assertThat(person().at("/serials")).isEmpty();
        assertThat(ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(),
                "qty", 1, "serial", "KG-002"))).has("warning")).isFalse();
    }

    @Test
    void twoLinesOfOneContainerKeepEachDepositItsOwnWay() {
        shop();
        String first = id("6kg gas refill");
        String other = ok(post("/items", owner, Map.of("name", "6kg gas refill, delivered", "price", 1700, "trackStock", false))).get("id").asText();
        String six = type("6kg cylinder");
        ok(post("/empties/link", owner, Map.of("itemId", other, "containerId", six, "mode", "SWAP")));
        ok(post("/orders", owner, Map.of("lines", List.of(Map.of("itemId", first, "qty", 1), Map.of("itemId", other, "qty", 1)),
                "payments", List.of(Map.of("method", "CASH", "amount", 3200)),
                "empties", Map.of("customer", JANE,
                        "lines", List.of(Map.of("itemId", first, "lent", 1), Map.of("itemId", other, "lent", 1)),
                        "deposits", List.of(Map.of("containerId", six, "amount", 1500, "method", "CASH"),
                                Map.of("containerId", six, "amount", 1000, "method", "MPESA", "reference", "SKJ3H5T2PQ"))))));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1500");
        assertThat(num(till().get("mpesaDepositsTaken"))).isEqualByComparingTo("1000");
    }

    @Test
    void anotherBrandIsNotTakenBackUntilTheShopSaysTheOwnersAgreed() {
        shop();
        String kgas = add("CYLINDER", 13, "K-Gas");
        String pro = add("CYLINDER", 13, "ProGas");
        ok(post("/empties/link", owner, Map.of("itemId", id("13kg gas refill"), "containerId", kgas, "mode", "SWAP")));
        assertThat(ok(get("/empties", owner)).at("/otherBrands").asBoolean()).isFalse();
        // The sale is saved and noted, never refused.
        sellWithEmpties(1, List.of(Map.of("containerId", pro, "qty", 1)));
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_OTHER_BRAND");
        String refill = id("13kg gas refill");
        ok(post("/orders", owner, Map.of("lines", line(refill, 1), "payments", List.of(Map.of("method", "CASH", "amount", 3400)),
                "empties", Map.of("customer", JANE, "lines", List.of(Map.of("itemId", refill, "lent", 1))))));
        Map<String, Object> back = Map.of("containerId", kgas, "customerId", person().get("customerId").asText(), "qty", 1, "broughtAs", pro);
        assertThat(post("/empties/return", owner, back).status()).isEqualTo(400);
        ok(call("PUT", "/settings", owner, Map.of("name", "Refills", "settings", Map.of("features", Map.of("empties", true, "otherBrandEmpties", true)))));
        ok(post("/empties/return", owner, back));
    }

    @Test
    void noPriceNeverMeansFree() {
        shop();
        String free = ok(post("/items", owner, Map.of("name", "Jerrycan water refill 1.5L", "price", 0, "trackStock", false))).get("id").asText();
        Res r = post("/orders", owner, Map.of("lines", List.of(Map.of("itemId", free, "qty", 1), Map.of("itemId", id("6kg gas refill"), "qty", 1)),
                "payments", List.of(Map.of("method", "CASH", "amount", 1500))));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().toString()).contains("has no price yet");
    }

    @Test
    void theCountCoversEmptiesAndWhatEachCustomerHas() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/orders", owner, sale(2, 0, 2, 0, "CASH", 3000)));
        String jane = person().get("customerId").asText();
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 3, "people", List.of(Map.of("customerId", jane, "qty", 1)))));
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("3");
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isEqualByComparingTo("1");
        assertThat(num(person().get("qty"))).isEqualByComparingTo("1");
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_CORRECTED");
    }

    @Test
    void anMpesaDepositIsInTheExpectedMpesaBothWays() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/orders", owner, sale(1, 0, 1, 1500, "MPESA", 1500)));
        assertThat(num(till().get("expectedMpesa"))).isEqualByComparingTo("1500");
        assertThat(num(till().get("mpesaDepositsTaken"))).isEqualByComparingTo("1500");
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("2500");
        ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1, "method", "MPESA")));
        assertThat(num(till().get("expectedMpesa"))).isZero();
        assertThat(num(till().get("mpesaDepositsBack"))).isEqualByComparingTo("1500");
    }

    @Test
    void aDepositTypedOnASavedBillIsKeptUntilItIsPaid() {
        shop();
        Map<String, Object> body = sale(1, 0, 1, 1500, "CASH", 0);
        body.remove("payments");
        JsonNode held = ok(post("/orders", owner, body));
        assertThat(num(held.at("/lines/0/emptiesDeposit"))).isEqualByComparingTo("1500");
        assertThat(num(till().get("depositsTaken"))).isZero();
        ok(post("/orders/" + held.get("id").asText() + "/pay", owner, Map.of("payments", List.of(Map.of("method", "CASH", "amount", 1500)))));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1500");
    }

    @Test
    void aRefundAfterALossDoesNotTakeAnEmptyAway() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 4)));
        String sale = ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500))).get("id").asText();
        ok(post("/empties/lost", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1, "how", "KEEP")));
        ok(post("/orders/" + sale + "/refund", owner, Map.of("reason", "Leak")));
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("4");
    }

    @Test
    void countsArePerBranchAndAReturnAtAnotherBranchSaysBoth() {
        shop();
        String six = type("6kg cylinder");
        String main = get("/branches", owner).at("/branches/0/id").asText();
        String west = ok(post("/branches", owner, Map.of("name", "Westlands"))).get("id").asText();
        String cashier = staff(owner, "CASHIER");
        String userId = get("/auth/me", cashier).at("/user/id").asText();
        ok(post("/branches/assign", owner, Map.of("userId", userId, "locationId", west)));
        ok(post("/shifts/open", cashier, Map.of("openingCash", 5000)));
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 2, "locationId", main)));
        ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500)));
        ok(post("/empties/return", cashier, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1)));
        assertThat(text("SELECT f.name || ' to ' || l.name FROM container_moves m JOIN locations f ON f.id = m.from_location_id "
                + "JOIN locations l ON l.id = m.location_id WHERE m.place = 'EMPTY' AND m.reason = 'RETURNED'")).endsWith(" to Westlands");
        for (JsonNode t : ok(get("/empties", cashier)).at("/types")) {
            if (t.get("name").asText().equals("6kg cylinder")) {
                assertThat(t.get("empty").isNull()).isTrue(); // Westlands has not counted
            }
        }
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("3");
        assertThat(num(typeRow("6kg cylinder").get("withCustomers"))).isZero();
    }

    @Test
    void onlyTheOwnerManagerAndCashierSeePhoneNumbers() {
        shop();
        ok(post("/orders", owner, sale(1, 0, 1, 0, "CASH", 1500)));
        assertThat(person().get("phone").asText()).isNotBlank();
        assertThat(ok(get("/empties", staff(owner, "STOREKEEPER"))).at("/people/0/phone").isNull()).isTrue();
    }

    // ---------------- the server says what deposit to collect ----------------

    private JsonNode savedBill(int qty, int deposit) {
        Map<String, Object> body = sale(qty, 0, qty, deposit, "CASH", 0);
        body.remove("payments");
        return ok(post("/orders", owner, body));
    }

    private Res payBill(JsonNode bill, String who, int amount, Object shown) {
        return post("/orders/" + bill.get("id").asText() + "/pay", who,
                Map.of("payments", List.of(Map.of("method", "CASH", "amount", amount)), "depositShown", shown));
    }

    @Test
    void loweringASavedBillLowersTheDepositThePageMustCollect() {
        shop();
        JsonNode bill = savedBill(2, 3000);
        String id = bill.get("id").asText();
        ok(call("PATCH", "/orders/" + id + "/lines/" + bill.at("/lines/0/id").asText(), owner, Map.of("qty", 1, "reason", "Only one")));
        JsonNode now = ok(get("/orders/" + id, owner));
        assertThat(num(now.at("/depositToCollect/cash"))).isEqualByComparingTo("1500");
        assertThat(num(now.at("/lines/0/depositToCollect"))).isEqualByComparingTo("1500");
        Res stale = payBill(bill, owner, 1500, 3000);
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.body().toString()).contains("The deposit changed to KES 1,500. Check the total and take payment again");
        assertThat(num(till().get("depositsTaken"))).isZero();
        ok(payBill(bill, owner, 1500, 1500));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1500");
    }

    @Test
    void lendingAnotherOnASavedBillKeepsTheFirstDeposit() {
        shop();
        JsonNode bill = savedBill(1, 1500);
        String id = bill.get("id").asText();
        String refill = id("6kg gas refill");
        JsonNode more = ok(post("/orders/" + id + "/lines", owner, Map.of("lines", line(refill, 1))));
        String second = more.at("/lines/1/id").asText();
        ok(post("/orders/" + id + "/pay", owner, Map.of("payments", List.of(Map.of("method", "CASH", "amount", 3000)), "depositShown", 3000,
                "empties", Map.of("customer", JANE, "lines", List.of(Map.of("itemId", refill, "lineId", second, "lent", 1)),
                        "deposits", List.of(Map.of("containerId", type("6kg cylinder"), "amount", 1500, "method", "CASH"))))));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("3000");
    }

    @Test
    void aPartPaymentBooksTheDepositOnceWhenItIsTaken() {
        shop();
        JsonNode bill = savedBill(1, 1500);
        JsonNode part = ok(payBill(bill, owner, 500, 1500));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1500");
        assertThat(num(part.at("/depositToCollect/cash"))).isZero();
        ok(payBill(bill, owner, 1000, 0));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1500");
    }

    @Test
    void aDepositFollowsTheSameTillAsTheCashPayment() {
        shop();
        String cashier = staff(owner, "CASHIER");
        String theirs = ok(post("/shifts/open", cashier, Map.of("openingCash", 100))).get("id").asText();
        Map<String, Object> body = sale(1, 0, 1, 1500, "CASH", 0);
        body.remove("payments");
        JsonNode bill = ok(post("/orders", cashier, body));
        String manager = staff(owner, "MANAGER");
        ok(payBill(bill, manager, 1500, 1500));
        assertThat(num(ok(get("/shifts/" + theirs, owner)).get("depositsTaken"))).isZero();
    }

    @Test
    void anOfflineSaleWithAnotherDepositTotalIsSavedAndNoted() {
        shop();
        Map<String, Object> body = sale(1, 0, 1, 1500, "CASH", 1500);
        body.put("offlineAt", java.time.Instant.now().minusSeconds(60).toString());
        body.put("depositShown", 3000);
        ok(post("/orders", owner, body));
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_DEPOSIT_CHANGED");
    }

    @Test
    void aRefundTakesTheEmptyOffTheBranchThatReceivedIt() {
        shop();
        String six = type("6kg cylinder");
        String main = get("/branches", owner).at("/branches/0/id").asText();
        String west = ok(post("/branches", owner, Map.of("name", "Westlands"))).get("id").asText();
        String cashier = staff(owner, "CASHIER");
        String userId = get("/auth/me", cashier).at("/user/id").asText();
        ok(post("/branches/assign", owner, Map.of("userId", userId, "locationId", west)));
        ok(post("/shifts/open", cashier, Map.of("openingCash", 5000)));
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 2, "locationId", main)));
        String sold = ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500))).get("id").asText();
        ok(post("/empties/return", cashier, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1)));
        ok(post("/orders/" + sold + "/refund", owner, Map.of("reason", "Leak")));
        assertThat(text("SELECT l.name || ' ' || sum(m.qty)::int FROM container_moves m JOIN locations l ON l.id = m.location_id "
                + "WHERE m.place = 'EMPTY' AND l.name = 'Westlands' GROUP BY l.name")).isEqualTo("Westlands 0");
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("2");
    }

    @Test
    void aPaymentOfOnlyTheDepositIsBookedOnce() {
        shop();
        JsonNode bill = savedBill(1, 1500);
        String id = bill.get("id").asText();
        ok(post("/orders/" + id + "/pay", owner, Map.of("payments", List.of(), "depositShown", 1500)));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1500");
        JsonNode now = ok(get("/orders/" + id, owner));
        assertThat(now.get("status").asText()).isEqualTo("OPEN");
        assertThat(num(now.at("/depositToCollect/cash"))).isZero();
        ok(payBill(bill, owner, 1500, 0));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("1500");
        Map<String, Object> body = sale(1, 0, 1, 1500, "CASH", 0);
        body.put("payments", List.of());
        body.put("depositShown", 1500);
        ok(post("/orders", owner, body));
        assertThat(num(till().get("depositsTaken"))).isEqualByComparingTo("3000");
    }

    @Test
    void aDepositOnAnOpenBillIsNotPaidOutByAReturn() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500)));
        String jane = person().get("customerId").asText();
        ok(payBill(savedBill(1, 1500), owner, 500, 1500));
        assertThat(num(person().get("depositHeld"))).isEqualByComparingTo("1500");
        assertThat(post("/empties/deposits/back", owner, Map.of("containerId", six, "customerId", jane, "amount", 3000, "reason", "Asked"))
                .status()).isEqualTo(400);
        ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", jane, "qty", 1)));
        assertThat(num(till().get("depositsBack"))).isEqualByComparingTo("1500");
        assertThat(post("/empties/deposits/back", owner, Map.of("containerId", six, "customerId", jane, "amount", 1500, "reason", "Asked"))
                .status()).isEqualTo(400);
    }

    @Test
    void refundingTwoReturnedSalesTakesBothEmptiesOut() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 4)));
        java.util.List<String> sales = new java.util.ArrayList<>();
        for (int i = 0; i < 2; i++) {
            sales.add(ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500))).get("id").asText());
            ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", person().get("customerId").asText(), "qty", 1)));
        }
        for (String sale : sales) {
            ok(post("/orders/" + sale + "/refund", owner, Map.of("reason", "Leak")));
        }
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isEqualByComparingTo("4");
    }

    @Test
    void aDepositForMoreThanIsNowOnTheBillIsGivenBackByAButton() {
        shop();
        JsonNode bill = savedBill(2, 3000);
        String id = bill.get("id").asText();
        ok(payBill(bill, owner, 500, 3000));
        assertThat(num(ok(get("/orders/" + id, owner)).get("depositToGiveBack"))).isZero();
        ok(call("PATCH", "/orders/" + id + "/lines/" + bill.at("/lines/0/id").asText(), owner, Map.of("qty", 1, "reason", "Only one")));
        assertThat(num(ok(get("/orders/" + id, owner)).get("depositToGiveBack"))).isEqualByComparingTo("1500");
        assertThat(num(ok(post("/empties/deposits/back", owner, Map.of("orderId", id, "extra", true))).get("amount"))).isEqualByComparingTo("1500");
        assertThat(num(till().get("depositsBack"))).isEqualByComparingTo("1500");
        assertThat(num(ok(get("/orders/" + id, owner)).get("depositToGiveBack"))).isZero();
        assertThat(post("/empties/deposits/back", owner, Map.of("orderId", id, "extra", true)).status()).isEqualTo(409);
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_DEPOSIT_BACK");
        // The line taken off altogether: all that is left of its deposit goes back.
        String hose = ok(post("/items", owner, Map.of("name", "Hose", "price", 900, "trackStock", false))).get("id").asText();
        ok(post("/orders/" + id + "/lines", owner, Map.of("lines", line(hose, 1))));
        ok(call("PATCH", "/orders/" + id + "/lines/" + bill.at("/lines/0/id").asText(), owner, Map.of("qty", 0, "reason", "Not taken")));
        assertThat(num(ok(get("/orders/" + id, owner)).get("depositToGiveBack"))).isEqualByComparingTo("1500");
    }

    private String text(String sql) {
        String tenant = ok(get("/auth/me", owner)).at("/tenant/id").asText();
        return new org.springframework.transaction.support.TransactionTemplate(txm).execute(st -> {
            jdbc.queryForObject("SELECT set_config('app.tenant', ?, true)", String.class, tenant);
            return jdbc.queryForObject(sql, String.class);
        });
    }

    @Test
    void aCancelledUnpaidBillGivesItsDepositBack() {
        shop();
        Map<String, Object> body = sale(1, 0, 1, 1500, "CASH", 0);
        body.remove("payments");
        String held = ok(post("/orders", owner, body)).get("id").asText();
        ok(post("/orders/" + held + "/void", owner, Map.of("reason", "M-Pesa prompt not used")));
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("1000");
        assertThat(ok(get("/empties", owner)).at("/people")).isEmpty();
    }

    @Test
    void lostContainersKeepTheDepositOrAreSoldAndTheMissingOnesAreLogged() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/orders", owner, sale(2, 0, 2, 1500, "CASH", 3000)));
        String jane = person().get("customerId").asText();
        ok(post("/empties/lost", owner, Map.of("containerId", six, "customerId", jane, "qty", 1, "how", "KEEP", "key", "l1")));
        assertThat(num(person().get("depositHeld"))).isEqualByComparingTo("750");
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("5500");
        int full = item(owner, "6kg gas refill").get("onHand").asInt();
        ok(post("/empties/lost", owner, Map.of("containerId", six, "customerId", jane, "qty", 1, "how", "SELL", "method", "CASH", "key", "l2")));
        // Paid 3,000 for it and had the other 750 of deposit back; no full cylinder leaves stock.
        assertThat(num(till().get("expectedCash"))).isEqualByComparingTo("7750");
        assertThat(item(owner, "6kg gas refill").get("onHand").asInt()).isEqualTo(full);
        assertThat(ok(get("/empties", owner)).at("/people")).isEmpty();
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_LOST");

        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 5)));
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 3)));
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_SHORT");
        JsonNode night = get("/night/" + get("/night", owner).at("/today").asText(), owner).body();
        assertThat(night.at("/empties/text").asText()).contains("4 missing").contains("12000");
    }

    @Test
    void swappingWithTheSupplierReceivesFullOnesAtTheBuyingPrice() {
        shop();
        String six = type("6kg cylinder");
        String refill = id("6kg gas refill");
        ok(post("/empties/count", owner, Map.of("containerId", six, "empties", 4)));
        assertThat(post("/empties/supplier", owner, Map.of("containerId", six, "itemId", refill, "qty", 5, "unitCost", 1350)).status()).isEqualTo(409);
        ok(post("/empties/supplier", owner, Map.of("containerId", six, "itemId", refill, "qty", 4, "unitCost", 1350)));
        assertThat(item(owner, "6kg gas refill").get("onHand").asInt()).isEqualTo(34);
        assertThat(num(item(owner, "6kg gas refill").get("cost"))).isEqualByComparingTo("1350");
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isZero();
        assertThat(get("/purchases", owner).body().toString()).contains("RECEIVED");
    }

    @Test
    void cashiersSellLendAndTakeBackButDoNotCountOrWriteOff() {
        shop();
        String cashier = staff(owner, "CASHIER");
        String six = type("6kg cylinder");
        Map<String, Object> body = sale(1, 0, 1, 500, "CASH", 1500);
        assertThat(post("/orders", cashier, body).status()).isEqualTo(409); // a cash deposit needs their till open
        ok(post("/shifts/open", cashier, Map.of("openingCash", 0)));
        ok(post("/orders", cashier, body));
        String jane = person().get("customerId").asText();
        ok(get("/empties", cashier));
        assertThat(post("/empties/count", cashier, Map.of("containerId", six, "empties", 1)).status()).isEqualTo(403);
        assertThat(post("/empties/lost", cashier, Map.of("containerId", six, "customerId", jane, "qty", 1, "how", "KEEP")).status()).isEqualTo(403);
        assertThat(post("/empties/opening", cashier, Map.of("containerId", six, "qty", 1, "customer", JANE)).status()).isEqualTo(403);
        assertThat(post("/empties/supplier", cashier, Map.of("containerId", six)).status()).isEqualTo(403);
        ok(post("/empties/return", cashier, Map.of("containerId", six, "customerId", jane, "qty", 1, "deposit", 500)));
        assertThat(get("/empties", staff(owner, "KITCHEN")).status()).isEqualTo(403);
    }

    @Test
    void anotherShopSeesAndChangesNothing() {
        shop();
        String six = type("6kg cylinder");
        ok(post("/orders", owner, sale(1, 0, 1, 500, "CASH", 1500)));
        String jane = person().get("customerId").asText();
        String theirRefill = id("6kg gas refill");
        shop();
        assertThat(ok(get("/empties", owner)).at("/people")).isEmpty();
        assertThat(post("/empties/return", owner, Map.of("containerId", six, "customerId", jane, "qty", 1)).status()).isEqualTo(404);
        assertThat(post("/empties/count", owner, Map.of("containerId", six, "empties", 1)).status()).isEqualTo(404);
        assertThat(post("/empties/link", owner, Map.of("itemId", theirRefill, "containerId", type("6kg cylinder"), "mode", "SWAP")).status()).isEqualTo(404);
        assertThat(post("/empties/link", owner, Map.of("itemId", id("6kg gas refill"), "containerId", six, "mode", "SWAP")).status()).isEqualTo(404);
        for (String table : List.of("container_types", "container_moves", "container_deposits")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class)).as(table).isZero();
        }
    }

    // ---------------- review: deposits are booked once, never paid out twice, never without the container ----------------

    @Test
    void aSaleHeldForAPromptAndThenPaidAgainBooksOneDeposit() {
        shop();
        String cashier = staff(owner, "CASHIER");
        String till = ok(post("/shifts/open", cashier, Map.of("openingCash", 0))).get("id").asText();
        Map<String, Object> held = sale(1, 0, 1, 1500, "CASH", 0);
        held.remove("payments");
        String first = ok(post("/orders", cashier, held)).get("id").asText();
        assertThat(post("/orders/" + first + "/void", cashier, Map.of("reason", "M-Pesa prompt not used")).status()).isEqualTo(403);
        ok(post("/orders", cashier, sale(1, 0, 1, 1500, "CASH", 1500)));
        assertThat(num(ok(get("/shifts/" + till, owner)).get("depositsTaken"))).isEqualByComparingTo("1500");
        // The held one books its own only if it is ever paid, and only once.
        ok(post("/orders/" + first + "/pay", cashier, sale(1, 0, 1, 1500, "CASH", 1500)));
        assertThat(num(ok(get("/shifts/" + till, owner)).get("depositsTaken"))).isEqualByComparingTo("3000");
    }

    @Test
    void aReturnedDepositIsNotPaidAgainWhenTheSaleIsRefunded() {
        shop();
        String six = type("6kg cylinder");
        String a = ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500))).get("id").asText();
        ok(post("/orders", owner, sale(1, 0, 1, 1500, "CASH", 1500)));
        String jane = person().get("customerId").asText();
        ok(post("/empties/return", owner, Map.of("containerId", six, "customerId", jane, "qty", 1, "deposit", 1500)));
        ok(post("/orders/" + a + "/refund", owner, Map.of("reason", "Leak")));
        assertThat(post("/empties/deposits/back", owner, Map.of("orderId", a, "method", "CASH")).status()).isEqualTo(409);
        assertThat(num(till().get("depositsBack"))).isEqualByComparingTo("1500");
        assertThat(num(person().get("depositHeld"))).isEqualByComparingTo("1500");
    }

    @Test
    void aDepositGoesBackOnlyWithItsContainerOrWithAManagerAndAReason() {
        shop();
        String cashier = staff(owner, "CASHIER");
        ok(post("/shifts/open", cashier, Map.of("openingCash", 5000)));
        String six = type("6kg cylinder");
        String sale = ok(post("/orders", cashier, sale(2, 0, 2, 3000, "CASH", 3000))).get("id").asText();
        String jane = person().get("customerId").asText();
        Map<String, Object> loose = Map.of("containerId", six, "customerId", jane, "amount", 100, "method", "CASH");
        assertThat(post("/empties/deposits/back", cashier, loose).status()).isIn(400, 403);
        assertThat(post("/empties/deposits/back", cashier, Map.of("orderId", sale, "method", "CASH")).status()).isEqualTo(400);
        assertThat(post("/empties/return", cashier, Map.of("containerId", six, "customerId", jane, "qty", 1, "deposit", 3000)).status()).isEqualTo(400);
        ok(post("/empties/return", cashier, Map.of("containerId", six, "customerId", jane, "qty", 1, "deposit", 1500)));
        assertThat(num(person().get("depositHeld"))).isEqualByComparingTo("1500");
        assertThat(get("/activity", owner).body().toString()).contains("EMPTIES_DEPOSIT_BACK").contains("Jane Wanjiku");
    }

    @Test
    void offForOtherShopsUntilSwitchedOnAndSetUpFromTheirProducts() {
        String t = token(signup("retail"));
        assertThat(get("/empties", t).status()).isEqualTo(403);
        ok(call("PUT", "/settings", t, Map.of("name", "Duka", "settings", Map.of("features", Map.of("empties", true)))));
        assertThat(ok(get("/empties", t)).at("/types")).isEmpty();
        ok(post("/items", t, Map.of("name", "6kg gas refill", "price", 1500, "trackStock", true)));
        ok(post("/items", t, Map.of("name", "20L water refill", "price", 150, "trackStock", false)));
        assertThat(ok(get("/empties", t)).at("/canSetUp").asBoolean()).isTrue();
        assertThat(ok(post("/empties/setup", t, Map.of())).at("/linked").asInt()).isEqualTo(2);
        assertThat(item(t, "20L water refill").get("containerMode").asText()).isEqualTo("WAIT");
        // Saving a product the old way keeps its link.
        ok(call("PUT", "/items/" + item(t, "6kg gas refill").get("id").asText(), t, Map.of("name", "6kg gas refill", "price", 1600, "trackStock", true)));
        assertThat(item(t, "6kg gas refill").get("containerMode").asText()).isEqualTo("SWAP");
    }

    private String add(String kind, Object size, String brand) {
        return ok(post("/empties/types", owner, Map.of("kind", kind, "size", size, "brand", brand, "worth", 3000, "deposit", 500))).get("id").asText();
    }

    private void sellWithEmpties(int qty, Object brought) {
        String refill = id("13kg gas refill");
        ok(post("/orders", owner, Map.of("lines", line(refill, qty), "payments", List.of(Map.of("method", "CASH", "amount", 3400 * qty)),
                "empties", Map.of("lines", List.of(Map.of("itemId", refill, "brought", brought))))));
    }

    @Test
    void sizesAndBrandsAreCountedApartAndOnlyTheSameSizeCanStandIn() {
        shop();
        String own13 = type("13kg cylinder");
        String six = type("6kg cylinder");
        String kgas13 = add("CYLINDER", 13, "K-Gas");
        String kgas6 = add("CYLINDER", 6, "K-Gas");
        assertThat(typeRow("K-Gas 13kg cylinder").get("brand").asText()).isEqualTo("K-Gas");
        assertThat(post("/empties/types", owner, Map.of("kind", "CYLINDER", "size", 13, "brand", "k-gas")).status()).isEqualTo(409);
        add("JERRYCAN", 18.9, "");
        assertThat(typeRow("18.9L jerrycan").get("unit").asText()).isEqualTo("L");
        for (String t : List.of(own13, six, kgas13, kgas6)) {
            ok(post("/empties/count", owner, Map.of("containerId", t, "empties", 0)));
        }
        // A 6kg empty handed over for a 13kg refill is not a swap: nothing is counted for either size.
        sellWithEmpties(1, List.of(Map.of("containerId", six, "qty", 1)));
        sellWithEmpties(1, List.of(Map.of("containerId", kgas6, "qty", 1)));
        assertThat(jdbcCount("NOT_ASKED")).isEqualByComparingTo("2");
        // Another brand of the same size is, and it is that brand which is now in the shop.
        sellWithEmpties(3, List.of(Map.of("containerId", kgas13, "qty", 2), Map.of("containerId", own13, "qty", 1)));
        assertThat(num(typeRow("K-Gas 13kg cylinder").get("empty"))).isEqualByComparingTo("2");
        assertThat(num(typeRow("13kg cylinder").get("empty"))).isEqualByComparingTo("1");
        assertThat(num(typeRow("6kg cylinder").get("empty"))).isZero();
        assertThat(num(typeRow("K-Gas 6kg cylinder").get("empty"))).isZero();

        // The same when a lent one comes back.
        String refill = id("13kg gas refill");
        ok(post("/orders", owner, Map.of("lines", line(refill, 1), "payments", List.of(Map.of("method", "CASH", "amount", 3400)),
                "empties", Map.of("customer", JANE, "lines", List.of(Map.of("itemId", refill, "lent", 1))))));
        String jane = person().get("customerId").asText();
        assertThat(post("/empties/return", owner, Map.of("containerId", own13, "customerId", jane, "qty", 1, "broughtAs", six)).status()).isEqualTo(400);
        ok(post("/empties/return", owner, Map.of("containerId", own13, "customerId", jane, "qty", 1, "broughtAs", kgas13)));
        assertThat(num(typeRow("K-Gas 13kg cylinder").get("empty"))).isEqualByComparingTo("3");
        assertThat(num(typeRow("13kg cylinder").get("empty"))).isEqualByComparingTo("1");
    }

    @Test
    void theOnlineMenuStillListsRefills() {
        shop();
        assertThat(get("/public/menu/" + slug, null).body().get("items").toString()).contains("6kg gas refill");
    }
}
