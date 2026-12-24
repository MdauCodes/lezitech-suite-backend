package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.etims.EtimsClient;
import com.lezitech.suite.etims.EtimsService;
import com.lezitech.suite.etims.StubEtimsClient;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Water, gas and cooking oil refill shops: sign-up answers, selling by the litre and by the amount the customer has. */
class RefillShopTest extends IntegrationTest {

    private static final String OIL = "Cooking oil (salad), loose";

    private String owner;

    @Autowired
    EtimsService etims;

    private Res signup(Map<String, Object> answers, boolean samples) {
        String email = "refill-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        Map<String, Object> body = new HashMap<>(Map.of("businessName", "Refill " + email.substring(7, 13), "sector", "retail",
                "subSector", "gas-water", "name", "Owner", "email", email, "password", "password123", "withSamples", samples));
        if (answers != null) {
            body.put("setupAnswers", answers);
        }
        return post("/auth/signup", null, body);
    }

    private void oilShop() {
        Res r = signup(Map.of("water", false, "gas", false, "oil", true), true);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        owner = token(r.body());
        post("/shifts/open", owner, Map.of("openingCash", 0));
    }

    private List<String> names(String token, String path) {
        List<String> out = new ArrayList<>();
        get(path, token).body().forEach(i -> out.add(i.get("name").asText()));
        return out;
    }

    private Res sell(Map<String, Object> line) {
        return post("/orders", owner, Map.of("lines", List.of(line)));
    }

    private BigDecimal onHand(String name) {
        return item(owner, name).get("onHand").decimalValue();
    }

    private BigDecimal total(Res r) {
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.at("/total").decimalValue();
    }

    private Res pay(String orderId, int amount) {
        return post("/orders/" + orderId + "/pay", owner, Map.of("payments", List.of(Map.of("method", "CASH", "amount", amount))));
    }

    private void price(String name, int price) {
        JsonNode i = item(owner, name);
        assertThat(call("PUT", "/items/" + i.get("id").asText(), owner, Map.of("name", name, "price", price, "unit", i.get("unit").asText(),
                "trackStock", true)).status()).isEqualTo(200);
    }

    @Test
    void eachSetOfAnswersGetsItsOwnCategories() {
        record Case(boolean water, boolean gas, boolean oil) {
        }
        for (Case c : new Case[]{new Case(true, false, false), new Case(false, true, false), new Case(true, true, false), new Case(true, true, true),
                new Case(false, false, true)}) {
            for (boolean samples : new boolean[]{true, false}) {
                Res r = signup(Map.of("water", c.water(), "gas", c.gas(), "oil", c.oil()), samples);
                assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
                List<String> want = new ArrayList<>();
                if (c.water()) want.add("Water");
                if (c.gas()) want.add("Gas");
                if (c.oil()) want.add("Cooking oil");
                String t = token(r.body());
                assertThat(names(t, "/categories")).as(c + " " + samples).containsExactlyInAnyOrderElementsOf(want);
                List<String> items = names(t, "/items");
                if (!samples) {
                    assertThat(items).isEmpty();
                    continue;
                }
                assertThat(items.contains("20L water refill")).isEqualTo(c.water());
                if (c.water()) {
                    for (String refill : List.of("20L water refill", "10L water refill", "5L water refill")) {
                        assertThat(item(t, refill).get("kind").asText()).isEqualTo("PRODUCT");
                        assertThat(item(t, refill).get("trackStock").asBoolean()).isFalse();
                    }
                }
                assertThat(items.contains("13kg gas refill")).isEqualTo(c.gas());
                assertThat(items.contains("Gas regulator")).isEqualTo(c.gas());
                assertThat(items.contains(OIL)).isEqualTo(c.oil());
            }
        }
    }

    /** A water refill has nothing to count: it sells with no stock, stays off the stock and low-stock lists and can be ordered online. */
    @Test
    void waterRefillsSellWithoutAStockCount() {
        Res r = signup(Map.of("water", true, "gas", false, "oil", false), true);
        owner = token(r.body());
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String id = item(owner, "20L water refill").get("id").asText();
        Res sale = sell(Map.of("itemId", id, "qty", 3));
        assertThat(total(sale)).isEqualByComparingTo("450");
        assertThat(total(pay(sale.at("/id").asText(), 450))).isEqualByComparingTo("450");
        assertThat(names(owner, "/stock")).contains("New 20L bottle with water").doesNotContain("20L water refill");
        assertThat(get("/reports/dashboard", owner).body().get("topItems").toString()).contains("20L water refill");
        assertThat(get("/reports/back-office", owner).body().get("lowStock").toString()).doesNotContain("water refill");
        assertThat(get("/public/menu/" + r.at("/tenant/slug").asText(), null).body().get("items").toString()).contains("20L water refill");
    }

    @Test
    void theAnswersComeBackWithTheSession() {
        Res r = signup(Map.of("water", false, "gas", false, "oil", true), false);
        assertThat(r.at("/tenant/settings/setupAnswers/oil").asBoolean()).isTrue();
        assertThat(r.at("/tenant/settings/setupAnswers/water").asBoolean(true)).isFalse();
    }

    @Test
    void savingOrImportingAnOilItemKeepsItInLitres() {
        oilShop();
        String id = item(owner, OIL).get("id").asText();
        assertThat(call("PUT", "/items/" + id, owner, Map.of("name", OIL, "price", 300, "trackStock", true)).status()).isEqualTo(200);
        assertThat(item(owner, OIL).get("unit").asText()).isEqualTo("L");
        Res in = post("/items/import", owner, Map.of("rows", List.of(Map.of("name", OIL, "price", 310, "unit", "pc"))));
        assertThat(in.status()).as(in.body().toString()).isEqualTo(200);
        assertThat(item(owner, OIL).get("unit").asText()).isEqualTo("L");
        assertThat(item(owner, OIL).get("price").decimalValue()).isEqualByComparingTo("310");
    }

    @Test
    void aBuyOneGetOneDealLeavesLitresAlone() {
        oilShop();
        String id = item(owner, OIL).get("id").asText();
        assertThat(post("/menu-tools/deals", owner, Map.of("name", "Oil 1+1", "kind", "BOGO", "buy", 1, "get", 1,
                "items", List.of(Map.of("itemId", id)))).status()).isEqualTo(200);
        assertThat(total(sell(Map.of("itemId", id, "qty", 2)))).isEqualByComparingTo("580");
    }

    @Test
    void theKitchenCannotSwapKilosForLitres() {
        JsonNode s = signup("restaurant");
        owner = token(s);
        String slug = s.at("/tenant/slug").asText();
        String table = get("/floors", owner).body().get(0).get("tables").get(0).get("id").asText();
        List<JsonNode> dishes = new ArrayList<>();
        get("/public/menu/" + slug, null).body().get("items").forEach(i -> {
            if (!i.get("soldOut").asBoolean() && i.get("options").isEmpty() && "MENU".equals(i.get("kind").asText())) {
                dishes.add(i);
            }
        });
        String[] units = {"kg", "L", "kg"};
        for (int i = 0; i < 3; i++) {
            assertThat(call("PUT", "/items/" + dishes.get(i).get("id").asText(), owner, Map.of("name", dishes.get(i).get("name").asText(),
                    "kind", "MENU", "price", 400, "unit", units[i], "soldByWeight", true, "trackStock", false)).status()).isEqualTo(200);
        }
        Res placed = post("/public/orders/" + slug, null, Map.of("tableId", table, "lines", List.of(Map.of("itemId", dishes.get(0).get("id").asText(), "qty", 1))));
        assertThat(placed.status()).as(placed.body().toString()).isEqualTo(200);
        String line = null;
        for (JsonNode t : get("/kitchen", owner).body()) {
            if (t.get("number").asInt() == placed.at("/number").asInt()) {
                line = t.at("/lines/0/id").asText();
            }
        }
        String reject = "/kitchen/lines/" + line + "/reject";
        assertThat(post(reject, owner, Map.of("reason", "finished", "substituteItemId", dishes.get(1).get("id").asText())).status()).isEqualTo(400);
        assertThat(post(reject, owner, Map.of("reason", "finished", "substituteItemId", dishes.get(2).get("id").asText())).status()).isEqualTo(200);
    }

    /** KES 50 at KES 290 a litre: eTIMS gets 50.00 and its tax, and a price that times 0.172 L gives 50.00. */
    @Test
    void etimsIsToldWhatWasBilled() {
        oilShop();
        assertThat(call("PUT", "/settings", owner, Map.of("settings", Map.of("kraPin", "P051234567X"))).status()).isEqualTo(200);
        List<EtimsClient.Invoice> sent = new ArrayList<>();
        StubEtimsClient stub = new StubEtimsClient();
        etims.useClient(new EtimsClient() {
            @Override
            public Signed sign(Invoice invoice) {
                sent.add(invoice);
                return stub.sign(invoice);
            }

            @Override
            public String name() {
                return "capture";
            }
        });
        try {
            Res sale = post("/orders", owner, Map.of("lines", List.of(Map.of("itemId", item(owner, OIL).get("id").asText(), "amount", 50)),
                    "payments", List.of(Map.of("method", "CASH", "amount", 50))));
            assertThat(total(sale)).isEqualByComparingTo("50");
            assertThat(sent).hasSize(1);
            EtimsClient.Line line = sent.get(0).lines().get(0);
            assertThat(line.qty()).isEqualByComparingTo("0.172");
            assertThat(line.unitPrice()).isEqualByComparingTo("290.70");
            assertThat(line.taxBand()).isEqualTo("B");
            assertThat(line.total()).isEqualByComparingTo("50.00");
            assertThat(line.tax()).isEqualByComparingTo("6.90");
            assertThat(line.qty().multiply(line.unitPrice()).setScale(2, java.math.RoundingMode.HALF_UP)).isEqualByComparingTo(line.total());
            assertThat(sent.get(0).total()).isEqualByComparingTo("50");
            assertThat(sent.get(0).tax()).isEqualByComparingTo("6.90");
        } finally {
            etims.useClient(stub);
        }
    }

    /** Cooking gas is zero-rated (VAT Act, Second Schedule para 27): refills carry 0% and reach eTIMS in band C. */
    @Test
    void gasRefillsAreZeroRatedAndEtimsGetsBandC() {
        owner = token(signup(Map.of("water", true, "gas", true, "oil", false), true).body());
        post("/shifts/open", owner, Map.of("openingCash", 0));
        for (String zero : List.of("6kg gas refill", "13kg gas refill")) {
            assertThat(item(owner, zero).get("taxRate").decimalValue()).as(zero).isZero();
        }
        for (String sixteen : List.of("New 6kg cylinder with gas", "Gas regulator", "20L water refill")) {
            assertThat(item(owner, sixteen).get("taxRate").decimalValue()).as(sixteen).isEqualByComparingTo("16");
        }
        assertThat(call("PUT", "/settings", owner, Map.of("settings", Map.of("kraPin", "P051234567X"))).status()).isEqualTo(200);
        List<EtimsClient.Invoice> sent = new ArrayList<>();
        StubEtimsClient stub = new StubEtimsClient();
        etims.useClient(new EtimsClient() {
            @Override
            public Signed sign(Invoice invoice) {
                sent.add(invoice);
                return stub.sign(invoice);
            }

            @Override
            public String name() {
                return "capture";
            }
        });
        try {
            Res sale = post("/orders", owner, Map.of("lines", line(item(owner, "6kg gas refill").get("id").asText(), 1),
                    "payments", List.of(Map.of("method", "CASH", "amount", 1500))));
            assertThat(total(sale)).isEqualByComparingTo("1500");
            assertThat(sent.get(0).lines().get(0).taxBand()).isEqualTo("C");
            assertThat(sent.get(0).tax()).isZero();
        } finally {
            etims.useClient(stub);
        }
    }

    /** The ready-made list: water refills are not counted, loose oil comes in by the litre with the count typed. */
    @Test
    void readyListRowsComeInReadyToSell() {
        Res r = signup(Map.of("water", true, "gas", false, "oil", true), false);
        owner = token(r.body());
        post("/shifts/open", owner, Map.of("openingCash", 0));
        Res in = post("/items/import", owner, Map.of("rows", List.of(
                Map.of("name", "Drinking water refill 1L", "group", "Drinking water refill", "size", "1L", "kind", "PRODUCT", "price", "10", "uncounted", "yes"),
                Map.of("name", "Drinking water refill 5L", "group", "Drinking water refill", "size", "5L", "kind", "PRODUCT", "price", "40", "uncounted", "yes"),
                Map.of("name", "Cooking oil (salad), loose", "kind", "PRODUCT", "unit", "L", "price", "290", "stock", "20", "measured", "yes"),
                Map.of("name", "Gas refill K-Gas 6kg", "kind", "PRODUCT", "price", "1500", "stock", "4"),
                Map.of("name", "Gas refill Afrigas 6kg", "kind", "PRODUCT", "price", "1500"))));
        assertThat(in.status()).as(in.body().toString()).isEqualTo(200);
        assertThat(in.at("/skipped").asInt()).as(in.body().toString()).isZero();
        JsonNode water = item(owner, "Drinking water refill 5L");
        assertThat(water.get("trackStock").asBoolean()).isFalse();
        assertThat(total(sell(Map.of("itemId", water.get("id").asText(), "qty", 1)))).isEqualByComparingTo("40");
        JsonNode oil = item(owner, OIL);
        assertThat(oil.get("unit").asText()).isEqualTo("L");
        assertThat(total(sell(Map.of("itemId", oil.get("id").asText(), "amount", 50)))).isEqualByComparingTo("50");
        assertThat(onHand("Gas refill K-Gas 6kg")).isEqualByComparingTo("4");
        // Added with "I'll count later": counted stock at 0 that a refill shop may sell at once, counted afterwards.
        JsonNode uncountedYet = item(owner, "Gas refill Afrigas 6kg");
        assertThat(uncountedYet.get("trackStock").asBoolean()).isTrue();
        assertThat(total(sell(Map.of("itemId", uncountedYet.get("id").asText(), "qty", 1)))).isEqualByComparingTo("1500");
    }

    @Test
    void anotherBusinessFollowsTheSameQuestions() {
        Res first = signup(Map.of("water", true, "gas", true, "oil", false), false);
        String mine = token(first.body());
        Map<String, Object> body = new HashMap<>(Map.of("name", "Oil corner", "sector", "retail", "subSector", "gas-water", "withSamples", true,
                "setupAnswers", Map.of("water", false, "gas", false, "oil", false)));
        Res none = post("/businesses", mine, body);
        assertThat(none.status()).as(none.body().toString()).isEqualTo(400);
        assertThat(none.at("/message").asText()).contains("at least one");
        body.put("setupAnswers", Map.of("water", false, "gas", false, "oil", true));
        Res added = post("/businesses", mine, body);
        assertThat(added.status()).as(added.body().toString()).isEqualTo(200);
        assertThat(names(token(added.body()), "/categories")).containsExactly("Cooking oil");
    }

    /** An older till sends only a quantity: litres and counted items are billed as before. */
    @Test
    void anOlderTillSendingOnlyAQuantityIsBilledAsBefore() {
        oilShop();
        String oil = item(owner, OIL).get("id").asText();
        Res r = post("/orders", owner, Map.of("lines", List.of(Map.of("itemId", oil, "qty", 0.172),
                Map.of("itemId", item(owner, "Empty 1L bottle").get("id").asText(), "qty", 3))));
        assertThat(total(r)).isEqualByComparingTo("110"); // 50 (49.88) and 3 bottles at 20
        assertThat(sell(Map.of("itemId", oil, "qty", 0)).at("/total").decimalValue()).isEqualByComparingTo("0");
    }

    /** A discount with cents leaves an amount line in whole shillings, and taking it off gives the amount back. */
    @Test
    void aDiscountWithCentsKeepsWholeShillings() {
        oilShop();
        price(OIL, 1400);
        String id = item(owner, OIL).get("id").asText();
        Res bill = sell(Map.of("itemId", id, "amount", 100, "discount", 0.5));
        assertThat(total(bill)).isEqualByComparingTo("100"); // 99.50 to whole shillings
        String path = "/orders/" + bill.at("/id").asText() + "/lines/" + bill.at("/lines/0/id").asText();
        assertThat(total(call("PATCH", path, owner, Map.of("discount", 0)))).isEqualByComparingTo("100");
        assertThat(total(call("PATCH", path, owner, Map.of("discount", 10.4)))).isEqualByComparingTo("90");
        assertThat(total(call("PATCH", path, owner, Map.of("discount", 0)))).isEqualByComparingTo("100");
    }

    /** One item sold as pieces and later by the litre: two rows in the reports, never one sum. */
    @Test
    void reportsNeverAddDifferentUnitsTogether() {
        oilShop();
        String id = item(owner, "Empty 1L bottle").get("id").asText();
        Res pieces = sell(Map.of("itemId", id, "qty", 2));
        assertThat(total(pay(pieces.at("/id").asText(), 40))).isEqualByComparingTo("40");
        assertThat(call("PUT", "/items/" + id, owner, Map.of("name", "Empty 1L bottle", "price", 20, "unit", "L", "soldByWeight", true,
                "trackStock", true)).status()).isEqualTo(200);
        Res litres = sell(Map.of("itemId", id, "qty", 1));
        assertThat(total(pay(litres.at("/id").asText(), 20))).isEqualByComparingTo("20");
        for (JsonNode rows : List.of(get("/reports/sales", owner).body().get("byItem"), get("/reports/dashboard", owner).body().get("topItems"))) {
            List<String> mine = new ArrayList<>();
            rows.forEach(x -> {
                if (x.get("name").asText().equals("Empty 1L bottle")) {
                    mine.add(x.get("unit").asText("piece") + " " + x.get("qty").decimalValue().stripTrailingZeros().toPlainString());
                }
            });
            assertThat(mine).containsExactlyInAnyOrder("piece 2", "L 1");
        }
    }

    @Test
    void noAnswerAtAllMeansWaterAndGasAndAllNoIsRefused() {
        Res plain = signup(null, true);
        assertThat(plain.status()).as(plain.body().toString()).isEqualTo(200);
        assertThat(names(token(plain.body()), "/categories")).containsExactlyInAnyOrder("Water", "Gas");
        Res none = signup(Map.of("water", false, "gas", false, "oil", false), false);
        assertThat(none.status()).isEqualTo(400);
        assertThat(none.at("/message").asText()).contains("at least one");
    }

    @Test
    void looseOilSellsByTheLitreAndByTheAmount() {
        oilShop();
        JsonNode oil = item(owner, OIL);
        String id = oil.get("id").asText();
        assertThat(oil.get("unit").asText()).isEqualTo("L");
        assertThat(oil.get("soldByWeight").asBoolean()).isTrue();
        BigDecimal start = onHand(OIL);

        Res litres = sell(Map.of("itemId", id, "qty", 0.75));
        assertThat(total(litres)).isEqualByComparingTo("218"); // 217.5, whole shillings
        assertThat(litres.at("/lines/0/unitName").asText()).isEqualTo("L");

        Res fifty = sell(Map.of("itemId", id, "amount", 50));
        assertThat(total(fifty)).isEqualByComparingTo("50");
        assertThat(fifty.at("/lines/0/qty").decimalValue()).isEqualByComparingTo("0.172");
        assertThat(total(pay(fifty.at("/id").asText(), 50) )).isEqualByComparingTo("50");
        assertThat(onHand(OIL)).isEqualByComparingTo(start.subtract(new BigDecimal("0.172")));
        assertThat(post("/orders/" + fifty.at("/id").asText() + "/refund", owner, Map.of("reason", "Spilt")).status()).isEqualTo(200);
        assertThat(onHand(OIL)).isEqualByComparingTo(start);

        // A quantity beside the amount is not used: the server works it out and bills the amount.
        for (Object sent : new Object[]{5, 0, 0.001}) {
            Res beside = sell(Map.of("itemId", id, "amount", 50, "qty", sent));
            assertThat(total(beside)).isEqualByComparingTo("50");
            assertThat(beside.at("/lines/0/qty").decimalValue()).isEqualByComparingTo("0.172");
        }
        // Forged: a price of the till's own, cents, nothing, too much.
        assertThat(sell(Map.of("itemId", id, "amount", 50, "unitPrice", 10)).status()).isEqualTo(400);
        assertThat(sell(Map.of("itemId", id, "amount", 50.5)).status()).isEqualTo(400);
        assertThat(sell(Map.of("itemId", id, "amount", 0)).status()).isEqualTo(400);
        assertThat(sell(Map.of("itemId", id, "amount", -50)).status()).isEqualTo(400);
        assertThat(sell(Map.of("itemId", id, "amount", 1000000)).status()).isEqualTo(400);
        assertThat(sell(Map.of("itemId", item(owner, "Empty 1L bottle").get("id").asText(), "amount", 50)).status()).isEqualTo(400);
        assertThat(sell(Map.of("name", "Oil", "unitPrice", 10, "amount", 50)).status()).isEqualTo(400);
        // A price typed for a quantity is still ignored: the bill has the item's price.
        assertThat(total(sell(Map.of("itemId", id, "qty", 1, "unitPrice", 10)))).isEqualByComparingTo("290");
        // No packs on litres.
        assertThat(sell(Map.of("itemId", id, "qty", 1, "asPack", true)).status()).isEqualTo(400);

        // Reports say litres.
        assertThat(total(pay(litres.at("/id").asText(), 218))).isEqualByComparingTo("218");
        String report = get("/reports/sales", owner).body().toString();
        assertThat(report).contains("\"unit\":\"L\"");
    }

    /** At 1,400 a unit, KES 100 is 0.071, which priced back is 99: the 100 the customer paid must survive every change. */
    @Test
    void theAmountPaidSurvivesLaterChanges() {
        oilShop();
        price(OIL, 1400);
        String id = item(owner, OIL).get("id").asText();
        String bottle = item(owner, "Empty 1L bottle").get("id").asText();
        Res bill = post("/orders", owner, Map.of("lines", List.of(Map.of("itemId", id, "amount", 100), Map.of("itemId", bottle, "qty", 1))));
        assertThat(total(bill)).isEqualByComparingTo("120");
        String order = bill.at("/id").asText();
        String line = null;
        for (JsonNode l : bill.body().get("lines")) {
            if (l.get("unitName").asText("").equals("L")) line = l.get("id").asText();
        }
        String path = "/orders/" + order + "/lines/" + line;
        assertThat(total(call("PATCH", path, owner, Map.of("note", "in own bottle")))).isEqualByComparingTo("120");
        assertThat(total(call("PATCH", path, owner, Map.of("qty", 0.071)))).isEqualByComparingTo("120");
        assertThat(total(call("PATCH", path, owner, Map.of("discount", 10)))).isEqualByComparingTo("110");
        assertThat(total(call("PATCH", path, owner, Map.of("discount", 0)))).isEqualByComparingTo("120");
        Res split = post("/orders/" + order + "/split", owner, Map.of("lineIds", List.of(line)));
        assertThat(total(split)).isEqualByComparingTo("100");
        // A new quantity is priced again.
        assertThat(total(call("PATCH", "/orders/" + split.at("/id").asText() + "/lines/" + line, owner, Map.of("qty", 1)))).isEqualByComparingTo("1400");

        // Sent later from a till that was offline, after the price changed: still the 100 that was paid.
        price(OIL, 1500);
        Map<String, Object> queued = Map.of("offlineAt", java.time.Instant.now().toString(), "idempotencyKey", UUID.randomUUID().toString(),
                "lines", List.of(Map.of("itemId", id, "amount", 100, "qty", 0.071)), "payments", List.of(Map.of("method", "CASH", "amount", 100)));
        Res offline = post("/orders", owner, queued);
        assertThat(total(offline)).isEqualByComparingTo("100");
        assertThat(offline.at("/status").asText()).isEqualTo("PAID");
        assertThat(offline.at("/lines/0/qty").decimalValue()).isEqualByComparingTo("0.067");
        // Sent again (the reply was lost): the same sale, not a second one.
        assertThat(post("/orders", owner, queued).at("/id").asText()).isEqualTo(offline.at("/id").asText());
    }

    @Test
    void kilosByAmountBillTheAmountTooAndCarcassRefusesLitres() {
        String email = "butcher-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        Res r = post("/auth/signup", null, Map.of("businessName", "Butcher " + email.substring(8, 14), "sector", "retail", "subSector", "butchery",
                "name", "Owner", "email", email, "password", "password123", "withSamples", true));
        owner = token(r.body());
        price("Steak", 1400);
        String steak = item(owner, "Steak").get("id").asText();
        Res sale = sell(Map.of("itemId", steak, "amount", 100));
        assertThat(total(sale)).isEqualByComparingTo("100");
        assertThat(sale.at("/lines/0/qty").decimalValue()).isEqualByComparingTo("0.071");
        assertThat(sale.at("/lines/0/unitName").asText()).isEqualTo("kg");

        // A cut changed to the litre is no longer meat by the kg.
        String mince = item(owner, "Sausages").get("id").asText();
        assertThat(call("PUT", "/items/" + mince, owner, Map.of("name", "Sausages", "price", 350, "unit", "L", "soldByWeight", true,
                "trackStock", true)).status()).isEqualTo(200);
        assertThat(item(owner, "Sausages").get("unit").asText()).isEqualTo("L");
        Res carcass = post("/carcasses", owner, Map.of("kind", "Beef", "weightKg", 100, "cost", 40000));
        assertThat(carcass.status()).as(carcass.body().toString()).isEqualTo(200);
        Res cut = post("/carcasses/" + carcass.at("/id").asText() + "/cut", owner, Map.of("cuts", List.of(Map.of("itemId", mince, "kg", 10)), "wasteKg", 0));
        assertThat(cut.status()).isEqualTo(400);
        assertThat(cut.at("/message").asText()).contains("not sold by the kg");
    }
}
