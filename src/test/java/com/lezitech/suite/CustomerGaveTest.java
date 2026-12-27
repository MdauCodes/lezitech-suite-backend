package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** "Customer gave / Give back": what is handed over and given back, and a till close that adds up. */
class CustomerGaveTest extends IntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private javax.sql.DataSource dataSource;

    private String owner;
    private String slug;
    private String shift;

    private JsonNode shop(String sector, String subSector) {
        String email = "gave-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        Map<String, Object> body = new HashMap<>(Map.of("businessName", "Gave " + email.substring(5, 11), "sector", sector,
                "name", "Owner", "email", email, "password", "password123", "withSamples", true));
        if (subSector != null) {
            body.put("subSector", subSector);
        }
        if ("gas-water".equals(subSector)) {
            body.put("setupAnswers", Map.of("water", true, "gas", true, "oil", false));
        }
        Res r = post("/auth/signup", null, body);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        owner = token(r.body());
        slug = r.at("/tenant/slug").asText();
        shift = ok(post("/shifts/open", owner, Map.of("openingCash", 1000))).get("id").asText();
        return r.body();
    }

    private void shop() {
        shop("retail", null);
    }

    private JsonNode ok(Res r) {
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body();
    }

    private static Map<String, Object> pay(String method, int amount, String code) {
        Map<String, Object> m = new HashMap<>(Map.of("method", method, "amount", amount));
        if (code != null) {
            m.put("reference", code);
        }
        return m;
    }

    private static Map<String, Object> sale(int price, List<Map<String, Object>> payments, Integer shown) {
        Map<String, Object> m = new HashMap<>(Map.of("lines", List.of(Map.of("name", "Goods", "unitPrice", price, "qty", 1)), "payments", payments));
        if (shown != null) {
            m.put("giveBackShown", shown);
        }
        return m;
    }

    private JsonNode till(String token, String id) {
        return ok(get("/shifts/" + id, token));
    }

    private void cashAndMpesa(int cash, int mpesa) {
        JsonNode t = till(owner, shift);
        assertThat(t.get("expectedCash").decimalValue()).as(t.toString()).isEqualByComparingTo(BigDecimal.valueOf(cash));
        assertThat(t.get("expectedMpesa").decimalValue()).as(t.toString()).isEqualByComparingTo(BigDecimal.valueOf(mpesa));
        JsonNode night = ok(get("/night/" + LocalDate.now(ZoneId.of("Africa/Nairobi")), owner)).at("/tills/0");
        assertThat(night.get("expectedCash").decimalValue()).isEqualByComparingTo(BigDecimal.valueOf(cash));
        assertThat(night.get("mpesa").decimalValue()).isEqualByComparingTo(BigDecimal.valueOf(mpesa));
    }

    private static void line(JsonNode order, String method, int amount, int given, int back) {
        for (JsonNode p : order.get("payments")) {
            if (method.equals(p.get("method").asText()) && "PAYMENT".equals(p.get("kind").asText())) {
                assertThat(p.get("amount").asDouble()).as(order.get("payments").toString()).isEqualTo(amount);
                assertThat(p.get("given").asDouble()).as(order.get("payments").toString()).isEqualTo(given);
                assertThat(p.get("givenBack").asDouble()).as(order.get("payments").toString()).isEqualTo(back);
                return;
            }
        }
        throw new AssertionError("No " + method + " payment: " + order.get("payments"));
    }

    @Test
    void aTotalWithCentsAllowsThePagesRoundingAndStoresTheServersFigure() {
        String owner = token(signup("retail"));
        post("/shifts/open", owner, Map.of("openingCash", 0));
        String item = post("/items", owner, Map.of("name", "Loose rice", "price", 876.35, "trackStock", false)).at("/id").asText();
        Map<String, Object> body = new HashMap<>(Map.of("lines", line(item, 1),
                "payments", List.of(Map.of("method", "CASH", "amount", 1000)), "giveBackShown", 120));
        assertThat(post("/orders", owner, body).status()).as("three shillings out is refused").isEqualTo(409);
        body.put("giveBackShown", 123.64999999999998);
        JsonNode p = ok(post("/orders", owner, body)).at("/payments/0");
        assertThat(p.get("givenBack").asDouble()).isEqualTo(123.65);
        assertThat(p.get("amount").asDouble()).isEqualTo(876.35);
    }

    @Test
    void cashExtraIsSavedAndNeverMovesAFigure() {
        shop();
        Res wrong = post("/orders", owner, sale(700, List.of(pay("CASH", 1000, null)), 200));
        assertThat(wrong.status()).as(wrong.body().toString()).isEqualTo(409);
        JsonNode o = ok(post("/orders", owner, sale(700, List.of(pay("CASH", 1000, null)), 300)));
        line(o, "CASH", 700, 1000, 300);
        line(ok(get("/orders/" + o.get("id").asText(), owner)), "CASH", 700, 1000, 300);
        cashAndMpesa(1700, 0);
        JsonNode t = till(owner, shift);
        assertThat(t.get("cashGiven").asDouble()).isEqualTo(1000);
        assertThat(t.get("changeGiven").asDouble()).isEqualTo(300);
        assertThat(t.get("sales").asDouble()).isEqualTo(700);
    }

    @Test
    void extraByMpesaComesOutOfTheDrawerAndBothTotalsAgree() {
        shop();
        // An older page does not say what it showed, so it is refused as before.
        assertThat(post("/orders", owner, sale(1000, List.of(pay("MPESA", 1150, "QWE1234567")), null)).status()).isEqualTo(400);
        JsonNode o = ok(post("/orders", owner, sale(1000, List.of(pay("MPESA", 1150, "QWE1234567")), 150)));
        line(o, "MPESA", 1000, 1150, 150);
        cashAndMpesa(850, 1150);
        assertThat(till(owner, shift).get("mpesaGivenBack").asDouble()).isEqualTo(150);
        assertThat(get("/activity", owner).body().toString()).contains("Gave back KES 150 in cash for M-Pesa code QWE1234567");
        // The same code cannot be turned into cash a second time.
        assertThat(post("/orders", owner, sale(100, List.of(pay("MPESA", 500, "qwe1234567")), 400)).status()).isEqualTo(409);
    }

    @Test
    void aSplitPaymentGivesBackFromCashFirstThenMpesa() {
        shop();
        JsonNode a = ok(post("/orders", owner, sale(1000, List.of(pay("CASH", 500, null), pay("MPESA", 700, "AAA1111111")), 200)));
        line(a, "CASH", 300, 500, 200);
        cashAndMpesa(1300, 700);
        JsonNode b = ok(post("/orders", owner, sale(1000, List.of(pay("CASH", 200, null), pay("MPESA", 1100, "BBB2222222")), 300)));
        line(b, "CASH", 0, 200, 200);
        line(b, "MPESA", 1000, 1100, 100);
        cashAndMpesa(1200, 1800);
    }

    @Test
    void cardTakesTheExactAmount() {
        shop();
        Res r = post("/orders", owner, sale(500, List.of(pay("CARD", 700, "SLIP1")), 200));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.at("/message").asText()).contains("exact amount");
    }

    @Test
    void aDepositAndASaleAreOneCustomerGaveAndOneGiveBack() {
        shop("retail", "gas-water");
        String refill = item(owner, "6kg gas refill").get("id").asText();
        int price = item(owner, "6kg gas refill").get("price").asInt();
        String six = null;
        for (JsonNode t : get("/empties", owner).at("/types")) {
            if (t.get("name").asText().equals("6kg cylinder")) {
                six = t.get("id").asText();
            }
        }
        int handed = price + 1500 + 250;
        // The till sends the sale's cash without the deposit, and the deposit on its own.
        JsonNode o = ok(post("/orders", owner, Map.of("lines", line(refill, 1),
                "empties", Map.of("customer", Map.of("name", "Jane", "phone", "0712345678"),
                        "lines", List.of(Map.of("itemId", refill, "brought", 0, "lent", 1)),
                        "deposits", List.of(Map.of("containerId", six, "amount", 1500, "method", "CASH"))),
                "depositShown", 1500, "giveBackShown", 250,
                "payments", List.of(pay("CASH", handed - 1500, null)))));
        line(o, "CASH", price, handed, 250);
        cashAndMpesa(1000 + price + 1500, 0);
    }

    @Test
    void aRefundGivesBackTheSalesShareOnlyNeverTheChangeAgain() {
        shop();
        String cash = ok(post("/orders", owner, sale(700, List.of(pay("CASH", 1000, null)), 300))).get("id").asText();
        ok(post("/orders/" + cash + "/void", owner, Map.of("reason", "Wrong item")));
        cashAndMpesa(1000, 0);
        String mpesa = ok(post("/orders", owner, sale(1000, List.of(pay("MPESA", 1150, "CCC3333333")), 150))).get("id").asText();
        ok(post("/orders/" + mpesa + "/void", owner, Map.of("reason", "Wrong item")));
        cashAndMpesa(850, 150);
        for (JsonNode p : get("/orders/" + mpesa, owner).at("/payments")) {
            if ("REFUND".equals(p.get("kind").asText())) {
                assertThat(p.get("amount").asDouble()).isEqualTo(-1000);
                assertThat(p.get("givenBack").isNull()).isTrue();
            }
        }
    }

    @Test
    void aCashierNeedsAManagerAboveAThousandBackForMpesa() {
        shop();
        String cashier = staff(owner, "CASHIER");
        staff(owner, "MANAGER");
        String manager = userId(owner, "MANAGER");
        // A product at its own price, so nothing else needs the manager.
        JsonNode goods = null;
        for (JsonNode i : get("/items", owner).body()) {
            if (i.get("price").asInt() > 0 && !i.path("soldByWeight").asBoolean() && i.path("options").isEmpty()) {
                goods = i;
                break;
            }
        }
        int price = goods.get("price").asInt();
        Map<String, Object> body = new HashMap<>(Map.of("lines", line(goods.get("id").asText(), 1),
                "payments", List.of(pay("MPESA", price + 1500, "DDD4444444")), "giveBackShown", 1500));
        Res noTill = post("/orders", cashier, body);
        assertThat(noTill.status()).as(noTill.body().toString()).isEqualTo(409);
        ok(post("/shifts/open", cashier, Map.of("openingCash", 3000)));
        Res asks = post("/orders", cashier, body);
        assertThat(asks.status()).as(asks.body().toString()).isEqualTo(403);
        assertThat(asks.at("/code").asText()).isEqualTo("APPROVAL_NEEDED");
        // A sale sent later from a till with no internet cannot skip the manager either.
        Map<String, Object> offline = new HashMap<>(body);
        offline.put("offlineAt", Instant.now().minus(1, ChronoUnit.HOURS).toString());
        assertThat(post("/orders", cashier, offline).status()).isEqualTo(403);
        body.put("approval", Map.of("userId", manager, "pin", "1234"));
        line(ok(post("/orders", cashier, body)), "MPESA", price, price + 1500, 1500);
        // Exactly KES 1,000 back needs nobody.
        ok(post("/orders", cashier, Map.of("lines", line(goods.get("id").asText(), 1),
                "payments", List.of(pay("MPESA", price + 1000, "EEE5555555")), "giveBackShown", 1000)));
    }

    @Test
    void aSaleMadeWithoutInternetIsRecordedOnce() {
        shop();
        Map<String, Object> body = sale(1000, List.of(pay("MPESA", 1150, "FFF6666666")), 150);
        body.put("offlineAt", Instant.now().minus(2, ChronoUnit.HOURS).toString());
        body.put("idempotencyKey", UUID.randomUUID().toString());
        JsonNode first = ok(post("/orders", owner, body));
        JsonNode again = ok(post("/orders", owner, body));
        assertThat(again.get("id").asText()).isEqualTo(first.get("id").asText());
        assertThat(again.get("payments")).hasSize(1);
        line(again, "MPESA", 1000, 1150, 150);
        cashAndMpesa(850, 1150);
    }

    @Test
    void twoTillsAtOnceCannotGiveCashTwiceForOneCode() {
        shop();
        for (int i = 0; i < 3; i++) {
            String code = "GGG777777" + i;
            var a = CompletableFuture.supplyAsync(() -> post("/orders", owner, sale(100, List.of(pay("MPESA", 300, code)), 200)));
            var b = CompletableFuture.supplyAsync(() -> post("/orders", owner, sale(100, List.of(pay("MPESA", 300, code)), 200)));
            assertThat(List.of(a.join().status(), b.join().status())).containsExactlyInAnyOrder(200, 409);
        }
        cashAndMpesa(400, 900);
    }

    @Test
    void anOlderPageWorksAsBefore() {
        shop();
        JsonNode o = ok(post("/orders", owner, sale(700, List.of(pay("CASH", 1000, null)), null)));
        assertThat(o.get("change").asDouble()).isEqualTo(300);
        line(o, "CASH", 700, 1000, 300);
        ok(post("/orders", owner, sale(500, List.of(pay("MPESA", 500, "HHH8888888")), null)));
        cashAndMpesa(1700, 500);
    }

    @Test
    void anotherShopCannotReachThisOnesMoney() {
        shop();
        String id = ok(post("/orders", owner, sale(700, List.of(pay("MPESA", 800, "III9999999")), 100))).get("id").asText();
        String mine = shift;
        String first = owner;
        String customer = ok(post("/customers", owner, Map.of("name", "Jane", "creditLimit", 5000))).get("id").asText();
        shop();
        assertThat(get("/orders/" + id, owner).status()).isEqualTo(404);
        assertThat(get("/shifts/" + mine, owner).status()).isEqualTo(404);
        assertThat(post("/customers/" + customer + "/settle", owner, Map.of("amount", 100, "given", 200, "method", "CASH", "giveBackShown", 100)).status())
                .isNotEqualTo(200);
        // Codes are each shop's own.
        ok(post("/orders", owner, sale(700, List.of(pay("MPESA", 800, "III9999999")), 100)));
        assertThat(till(first, mine).get("expectedCash").asDouble()).isEqualTo(900);
        cashAndMpesa(900, 800);
    }

    @Test
    void aCustomerPayingTheirAccountGetsChangeOrKeepsItForNextTime() {
        shop();
        String customer = ok(post("/customers", owner, Map.of("name", "Jane", "creditLimit", 5000))).get("id").asText();
        Map<String, Object> onAccount = sale(2000, List.of(pay("CREDIT", 2000, null)), null);
        onAccount.put("customerId", customer);
        ok(post("/orders", owner, onAccount));
        // Change given: 500 of 2,000 paid from a 1,000 note.
        Map<String, Object> change = new HashMap<>(Map.of("amount", 500, "given", 1000, "method", "CASH", "giveBackShown", 500,
                "idempotencyKey", UUID.randomUUID().toString()));
        assertThat(ok(post("/customers/" + customer + "/settle", owner, change)).get("balance").asDouble()).isEqualTo(1500);
        assertThat(ok(post("/customers/" + customer + "/settle", owner, change)).get("balance").asDouble()).isEqualTo(1500);
        cashAndMpesa(1500, 0);
        // Extra by M-Pesa, given back from the drawer.
        ok(post("/customers/" + customer + "/settle", owner, Map.of("amount", 500, "given", 650, "method", "MPESA", "reference", "JJJ1010101", "giveBackShown", 150)));
        cashAndMpesa(1350, 650);
        // Kept for next time: the whole 1,500 goes on the account, 500 more than is left.
        assertThat(ok(post("/customers/" + customer + "/settle", owner, Map.of("amount", 1500, "given", 1500, "method", "CASH", "giveBackShown", 0)))
                .get("balance").asDouble()).isEqualTo(-500);
        cashAndMpesa(2850, 650);
        assertThat(post("/customers/" + customer + "/settle", owner, Map.of("amount", 100, "given", 200, "method", "BANK", "giveBackShown", 100)).status()).isEqualTo(400);
        // An older page sends neither field.
        ok(post("/customers/" + customer + "/settle", owner, Map.of("amount", 100, "method", "CASH")));
        cashAndMpesa(2950, 650);
        JsonNode t = till(owner, shift);
        assertThat(t.get("accountCash").asDouble()).isEqualTo(2100);
        // Only the sale put on the account; money paid onto it is not sales.
        assertThat(t.get("sales").asDouble()).isEqualTo(2000);
    }

    @Test
    void cateringTakesExtraAndGivesItBack() {
        shop("restaurant", "canteen");
        String dish = item(owner, "Catering: buffet").get("id").asText();
        Map<String, Object> order = new HashMap<>(Map.of("name", "Wanjiru", "phone", "0712345678",
                "date", LocalDate.now(ZoneId.of("Africa/Nairobi")).plusDays(5).toString(), "time", "13:00", "place", "Karen", "people", 10,
                "lines", List.of(Map.of("itemId", dish, "qty", 1, "perPerson", true))));
        order.put("deposit", 1000);
        order.put("depositMethod", "CASH");
        order.put("given", 1500);
        order.put("giveBackShown", 500);
        JsonNode c = ok(post("/catering", owner, order));
        String id = c.get("id").asText();
        int left = c.get("balance").asInt();
        cashAndMpesa(2000, 0);
        assertThat(post("/catering/" + id + "/pay", owner, Map.of("amount", 500, "given", 700, "method", "CARD", "giveBackShown", 200)).status()).isEqualTo(400);
        ok(post("/catering/" + id + "/pay", owner, Map.of("amount", left, "given", left + 200, "method", "MPESA", "reference", "KKK2020202", "giveBackShown", 200)));
        cashAndMpesa(1800, left + 200);
        JsonNode bill = ok(get("/catering", owner)).at("/orders/0");
        assertThat(bill.get("balance").asInt()).isZero();
    }

    @Test
    void rentTakenInPersonCountsWhatWasHandedOver() throws Exception {
        shop("property", null);
        String unit = null;
        for (JsonNode u : get("/property/units", owner).body()) {
            if ("S03".equals(u.get("name").asText())) {
                unit = u.get("id").asText();
            }
        }
        String lease = ok(post("/property/leases", owner, Map.of("spaceId", unit, "tenantName", "Mama S03", "phone", "0712345678",
                "rent", 1000, "serviceCharge", 0, "startsOn", LocalDate.now(ZoneId.of("Africa/Nairobi")).toString()))).get("id").asText();
        JsonNode r = ok(post("/property/leases/" + lease + "/payments", owner,
                Map.of("amount", 300, "given", 500, "method", "CASH", "giveBackShown", 200)));
        assertThat(r.get("given").asDouble()).isEqualTo(500);
        assertThat(r.get("givenBack").asDouble()).isEqualTo(200);
        cashAndMpesa(1300, 0);
        ok(post("/market/collect", owner, Map.of("leaseId", lease, "amount", 100, "given", 200, "giveBackShown", 100)));
        cashAndMpesa(1400, 0);
        ok(post("/property/leases/" + lease + "/payments", owner,
                Map.of("amount", 200, "given", 250, "method", "MPESA", "reference", "LLL3030303", "giveBackShown", 50)));
        cashAndMpesa(1350, 250);
        waitsFor(get("/auth/me", owner).at("/tenant/id").asText(), "LLL5555555", () -> post("/property/leases/" + lease + "/payments", owner,
                Map.of("amount", 100, "method", "MPESA", "reference", "LLL5555555")));
        rentAndTillOnOneInvoiceNeverWaitOnEachOther(get("/auth/me", owner).at("/tenant/id").asText(), lease);
    }

    @Test
    void theRiderGivesChangeAtTheDoorAndTheHandInAddsUp() {
        JsonNode s = shop("restaurant", null);
        ok(post("/delivery/settings", owner, Map.of("online", true, "payFirst", true, "payAtDoor", true)));
        String area = ok(post("/delivery/areas", owner, Map.of("name", "Kilimani", "fee", 150, "riderPay", 100, "minutes", 25))).get("id").asText();
        String rider = staff(owner, "RIDER");
        String dish = null;
        int price = 0;
        for (JsonNode i : get("/public/menu/" + slug, null).at("/items")) {
            if (!i.path("soldOut").asBoolean() && i.path("options").isEmpty() && "MENU".equals(i.path("kind").asText())) {
                dish = i.get("id").asText();
                price = i.get("price").asInt();
                break;
            }
        }
        int total = price + 150;
        String cashTrip = place(area, dish);
        String mpesaTrip = place(area, dish);
        for (String id : List.of(cashTrip, mpesaTrip)) {
            ok(post("/delivery/" + id + "/rider", rider, Map.of()));
            ok(post("/delivery/" + id + "/picked", rider, Map.of()));
        }
        ok(post("/delivery/" + cashTrip + "/delivered", rider, Map.of("how", "CASH", "given", total + 50, "giveBackShown", 50)));
        ok(post("/delivery/" + mpesaTrip + "/delivered", rider,
                Map.of("how", "MPESA", "reference", "MMM4040404", "given", total + 80, "giveBackShown", 80)));
        String riderId = get("/delivery", owner).at("/riders/0/id").asText();
        assertThat(get("/delivery", owner).at("/riders/0/cashWithThem").asDouble()).isEqualTo(total - 80);
        JsonNode in = ok(post("/delivery/riders/" + riderId + "/hand-in", owner, Map.of("counted", total - 80)));
        assertThat(in.get("short").asDouble()).isZero();
        cashAndMpesa(1000 + total - 80, total + 80);
        JsonNode t = till(owner, shift);
        assertThat(t.get("changeGiven").asDouble()).isEqualTo(50);
        assertThat(t.get("cashGiven").asDouble()).isEqualTo(total + 50);
    }

    @Test
    void thisPaymentsChangeIsSaidOnceAndASecondExactPaymentHasNone() {
        shop();
        String bill = ok(post("/orders", owner, Map.of("lines", List.of(Map.of("name", "Goods", "unitPrice", 1000, "qty", 1))))).get("id").asText();
        JsonNode first = ok(post("/orders/" + bill + "/pay", owner,
                Map.of("payingNow", 400, "payments", List.of(pay("MPESA", 500, "GGG1111111")), "giveBackShown", 100)));
        assertThat(first.get("change").asDouble()).isEqualTo(100);
        assertThat(first.get("changeMpesa").asDouble()).isEqualTo(100);
        JsonNode second = ok(post("/orders/" + bill + "/pay", owner, Map.of("payments", List.of(pay("CASH", 600, null)))));
        assertThat(second.get("change").asDouble()).isZero();
        assertThat(second.get("changeMpesa").asDouble()).isZero();
    }

    @Test
    void aBillWithNothingOnItTakesNoMpesaAndCashBehavesAsBefore() {
        shop();
        String empty = ok(post("/orders", owner, Map.of("lines", List.of()))).get("id").asText();
        assertThat(post("/orders/" + empty + "/pay", owner,
                Map.of("payments", List.of(pay("MPESA", 1000, "HHH2222222")), "giveBackShown", 1000, "deposit", true)).status()).isEqualTo(400);
        assertThat(get("/orders/" + empty, owner).at("/status").asText()).isEqualTo("OPEN");
        cashAndMpesa(1000, 0);
        // A deposit on a bill bigger than what is on it is not M-Pesa to give back.
        String small = ok(post("/orders", owner, Map.of("lines", List.of(Map.of("name", "Goods", "unitPrice", 500, "qty", 1))))).get("id").asText();
        assertThat(post("/orders/" + small + "/pay", owner,
                Map.of("payments", List.of(pay("MPESA", 1000, "III3333333")), "giveBackShown", 500, "deposit", true)).status()).isEqualTo(400);
        // Cash on an empty bill would not be written down, so it is refused and the bill stays open.
        Res cash = post("/orders/" + empty + "/pay", owner, Map.of("payments", List.of(pay("CASH", 1000, null)), "deposit", true));
        assertThat(cash.status()).as(cash.body().toString()).isEqualTo(400);
        assertThat(cash.at("/message").asText()).isEqualTo("Nothing is on this bill yet, so there is nothing to pay. Add the room or items first");
        assertThat(get("/orders/" + empty, owner).at("/status").asText()).isEqualTo("OPEN");
        cashAndMpesa(1000, 0);
        assertThat(till(owner, shift).get("changeGiven").asDouble()).isZero();
        // With no money typed (an older page sends 0) the free bill still closes.
        JsonNode closed = ok(post("/orders/" + empty + "/pay", owner, Map.of("payments", List.of(pay("CASH", 0, null)))));
        assertThat(closed.get("status").asText()).isEqualTo("PAID");
        assertThat(closed.get("payments")).isEmpty();
        // A sale already made without internet is kept, whatever was typed.
        Map<String, Object> offline = new HashMap<>(Map.of("lines", List.of(), "payments", List.of(pay("CASH", 100, null))));
        offline.put("offlineAt", Instant.now().minus(1, ChronoUnit.HOURS).toString());
        ok(post("/orders", owner, offline));
    }

    @Test
    void aPartPaymentByMpesaWithExtraGivesTheExtraBack() {
        shop();
        String bill = ok(post("/orders", owner, Map.of("lines", List.of(Map.of("name", "Goods", "unitPrice", 1000, "qty", 1))))).get("id").asText();
        // What the page sends for "paying 400 now, sent 500".
        JsonNode o = ok(post("/orders/" + bill + "/pay", owner, Map.of("payments", List.of(pay("MPESA", 500, "PPP1234567")),
                "payingNow", 400, "deposit", false, "giveBackShown", 100)));
        line(o, "MPESA", 400, 500, 100);
        assertThat(o.get("status").asText()).isEqualTo("OPEN");
        cashAndMpesa(900, 500);
    }

    /**
     * Holds one code the way a payment with extra money does while it saves, and shows that every other place writing
     * that code waits for it. Without the lock the second thread finishes at once.
     */
    @Test
    void everyPlaceThatWritesAnMpesaCodeWaitsForTheOneHoldingIt() throws Exception {
        String tenant = shop("retail", "gas-water").at("/tenant/id").asText();
        String bill = ok(post("/orders", owner, Map.of("lines", List.of(Map.of("name", "Goods", "unitPrice", 100, "qty", 1))))).get("id").asText();
        waitsFor(tenant, "LLL1111111", () -> post("/orders/" + bill + "/pay", owner,
                Map.of("payments", List.of(pay("MPESA", 100, "lll1111111 ")))));
        waitsFor(tenant, "LLL2222222", () -> post("/orders", owner, sale(100, List.of(pay("MPESA", 100, "LLL2222222")), null)));
        String refill = item(owner, "6kg gas refill").get("id").asText();
        String six = null;
        for (JsonNode t : get("/empties", owner).at("/types")) {
            if ("6kg cylinder".equals(t.get("name").asText())) {
                six = t.get("id").asText();
            }
        }
        Map<String, Object> empties = Map.of("customer", Map.of("name", "Jane", "phone", "0712345678"),
                "lines", List.of(Map.of("itemId", refill, "brought", 0, "lent", 1)),
                "deposits", List.of(Map.of("containerId", six, "amount", 1500, "method", "MPESA", "reference", "LLL3333333")));
        int price = item(owner, "6kg gas refill").get("price").asInt();
        waitsFor(tenant, "LLL3333333", () -> post("/orders", owner,
                Map.of("lines", line(refill, 1), "empties", empties, "payments", List.of(pay("CASH", price, null)))));
        String customer = ok(post("/customers", owner, Map.of("name", "Ann", "phone", "0722000111"))).get("id").asText();
        waitsFor(tenant, "LLL4444444", () -> post("/customers/" + customer + "/settle", owner,
                Map.of("method", "MPESA", "amount", 200, "reference", "LLL4444444")));
        // Exact payments are still not refused when one message is split over two bills.
        ok(post("/orders", owner, sale(100, List.of(pay("MPESA", 100, "LLL2222222")), null)));
    }

    /** Rent and a till payment with one code, on one invoice, at once: both lock the invoice before the code. */
    private void rentAndTillOnOneInvoiceNeverWaitOnEachOther(String tenant, String lease) {
        ok(post("/property/invoices/generate", owner, Map.of("period", LocalDate.now(ZoneId.of("Africa/Nairobi")).toString().substring(0, 7))));
        String invoice = null;
        for (JsonNode o : get("/orders?status=OPEN&kind=INVOICE", owner).body()) {
            if ("Mama S03".equals(o.path("customerName").asText())) {
                invoice = o.get("id").asText();
            }
        }
        assertThat(invoice).as("an open rent invoice").isNotNull();
        String id = invoice;
        CompletableFuture<Res> rent;
        CompletableFuture<Res> till;
        try (java.sql.Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))")) {
                ps.setString(1, tenant + ":mpesa:LLL6666666");
                ps.execute();
                rent = CompletableFuture.supplyAsync(() -> post("/property/leases/" + lease + "/payments", owner,
                        Map.of("amount", 50, "method", "MPESA", "reference", "LLL6666666")));
                Thread.sleep(700);
                till = CompletableFuture.supplyAsync(() -> post("/orders/" + id + "/pay", owner,
                        Map.of("payments", List.of(pay("MPESA", 50, "LLL6666666")))));
                Thread.sleep(700);
            } finally {
                c.rollback();
            }
            ok(rent.get(30, java.util.concurrent.TimeUnit.SECONDS));
            ok(till.get(30, java.util.concurrent.TimeUnit.SECONDS));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private void waitsFor(String tenant, String code, java.util.function.Supplier<Res> call) throws Exception {
        CompletableFuture<Res> other;
        try (java.sql.Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))")) {
                ps.setString(1, tenant + ":mpesa:" + code);
                ps.execute();
                other = CompletableFuture.supplyAsync(call);
                Thread.sleep(1500);
                assertThat(other.isDone()).as("saved while another payment held code " + code).isFalse();
            } finally {
                c.rollback();
            }
        }
        ok(other.get(30, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test
    void oneMpesaCodeNeverGivesCashBackTwice() {
        shop("retail", "gas-water");
        Res twice = post("/orders", owner, sale(1000, List.of(pay("MPESA", 600, "JJJ4444444"), pay("MPESA", 600, "jjj4444444 ")), 200));
        assertThat(twice.status()).as(twice.body().toString()).isEqualTo(409);
        String refill = item(owner, "6kg gas refill").get("id").asText();
        String six = null;
        for (JsonNode t : get("/empties", owner).at("/types")) {
            if ("6kg cylinder".equals(t.get("name").asText())) {
                six = t.get("id").asText();
            }
        }
        Map<String, Object> empties = Map.of("customer", Map.of("name", "Jane", "phone", "0712345678"),
                "lines", List.of(Map.of("itemId", refill, "brought", 0, "lent", 1)),
                "deposits", List.of(Map.of("containerId", six, "amount", 1500, "method", "MPESA", "reference", "KKK5555555")));
        // One M-Pesa message for the sale, its deposit and something extra is one payment, not two.
        ok(post("/orders", owner, Map.of("lines", line(refill, 1), "empties", empties,
                "payments", List.of(pay("MPESA", 1600, "KKK5555555")), "giveBackShown", 100)));
        Res again = post("/orders", owner, sale(1000, List.of(pay("MPESA", 1100, "KKK5555555")), 100));
        assertThat(again.status()).as(again.body().toString()).isEqualTo(409);
    }

    @Test
    void theThousandLimitRunsOverTheDayForOneCustomerAcrossScreens() {
        shop("property", null);
        String cashier = staff(owner, "ACCOUNTANT");
        staff(owner, "MANAGER");
        String manager = userId(owner, "MANAGER");
        ok(post("/shifts/open", cashier, Map.of("openingCash", 3000)));
        String unit = null;
        for (JsonNode u : get("/property/units", owner).body()) {
            if ("S03".equals(u.get("name").asText())) {
                unit = u.get("id").asText();
            }
        }
        JsonNode lease = ok(post("/property/leases", owner, Map.of("spaceId", unit, "tenantName", "Mama S03", "phone", "0712345678",
                "rent", 1000, "serviceCharge", 0, "startsOn", LocalDate.now(ZoneId.of("Africa/Nairobi")).toString())));
        String leaseId = lease.get("id").asText();
        String customer = lease.get("customerId").asText();
        ok(post("/customers/" + customer + "/settle", cashier,
                Map.of("amount", 100, "given", 700, "method", "MPESA", "reference", "LLL6666666", "giveBackShown", 600)));
        Map<String, Object> rent = new HashMap<>(Map.of("amount", 100, "given", 700, "method", "MPESA", "reference", "MMM7777777", "giveBackShown", 600));
        Res asks = post("/property/leases/" + leaseId + "/payments", cashier, rent);
        assertThat(asks.status()).as(asks.body().toString()).isEqualTo(403);
        assertThat(asks.at("/code").asText()).isEqualTo("APPROVAL_NEEDED");
        rent.put("approval", Map.of("userId", manager, "pin", "1234"));
        ok(post("/property/leases/" + leaseId + "/payments", cashier, rent));
        boolean named = false;
        for (JsonNode e : get("/activity", owner).at("/entries")) {
            named |= "MPESA_CHANGE".equals(e.get("kind").asText()) && !e.path("approvedBy").asText("").isEmpty()
                    && !"null".equals(e.path("approvedBy").asText());
        }
        assertThat(named).as("the manager who approved is written down").isTrue();
        // An owner is never asked, however much it is.
        ok(post("/customers/" + customer + "/settle", owner,
                Map.of("amount", 100, "given", 5100, "method", "MPESA", "reference", "NNN8888888", "giveBackShown", 5000)));
    }

    @Test
    void changeAtTheDoorComesOffTheTillThatReceivesTheRidersMoney() {
        shop("restaurant", null);
        ok(post("/delivery/settings", owner, Map.of("online", true, "payFirst", true, "payAtDoor", true)));
        String area = ok(post("/delivery/areas", owner, Map.of("name", "Kilimani", "fee", 150, "riderPay", 100, "minutes", 25))).get("id").asText();
        String rider = staff(owner, "RIDER");
        String cashier = staff(owner, "CASHIER");
        String theirs = ok(post("/shifts/open", cashier, Map.of("openingCash", 3000))).get("id").asText();
        String dish = null;
        int price = 0;
        for (JsonNode i : get("/public/menu/" + slug, null).at("/items")) {
            if (!i.path("soldOut").asBoolean() && i.path("options").isEmpty() && "MENU".equals(i.path("kind").asText())) {
                dish = i.get("id").asText();
                price = i.get("price").asInt();
                break;
            }
        }
        int total = price + 150;
        String trip = place(area, dish);
        ok(post("/delivery/" + trip + "/rider", rider, Map.of()));
        ok(post("/delivery/" + trip + "/picked", rider, Map.of()));
        // The owner, whose till is open, marks it done for the rider.
        ok(post("/delivery/" + trip + "/delivered", owner,
                Map.of("how", "MPESA", "reference", "PPP9999999", "given", total + 80, "giveBackShown", 80)));
        cashAndMpesa(1000, 0);
        String riderId = get("/delivery", owner).at("/riders/0/id").asText();
        ok(post("/delivery/riders/" + riderId + "/hand-in", cashier, Map.of()));
        // The office reads it: a cashier counting blind is not shown the figures.
        JsonNode t = till(owner, theirs);
        assertThat(t.get("expectedCash").asDouble()).isEqualTo(3000 - 80);
        assertThat(t.get("expectedMpesa").asDouble()).isEqualTo(total + 80);
        assertThat(till(owner, shift).get("expectedCash").asDouble()).isEqualTo(1000);
    }

    @Test
    void rentKeptAsCreditAndGivenBackInCashLeavesTheTill() {
        shop("property", null);
        String unit = null;
        for (JsonNode u : get("/property/units", owner).body()) {
            if ("S03".equals(u.get("name").asText())) {
                unit = u.get("id").asText();
            }
        }
        String lease = ok(post("/property/leases", owner, Map.of("spaceId", unit, "tenantName", "Mama S03", "phone", "0712345678",
                "rent", 1000, "serviceCharge", 0, "startsOn", LocalDate.now(ZoneId.of("Africa/Nairobi")).toString()))).get("id").asText();
        ok(post("/property/leases/" + lease + "/payments", owner, Map.of("amount", 1500, "method", "CASH")));
        cashAndMpesa(2500, 0);
        ok(post("/property/leases/" + lease + "/refund", owner, Map.of("amount", 500, "method", "CASH")));
        cashAndMpesa(2000, 0);
    }

    private String place(String area, String dish) {
        int number = ok(post("/public/orders/" + slug, null, Map.of("lines", List.of(Map.of("itemId", dish, "qty", 1)),
                "delivery", Map.of("phone", "0722000111", "name", "Wanjiku", "areaId", area, "address", "Argwings Kodhek Rd",
                        "landmark", "Blue gate", "payAtDoor", true)))).get("number").asInt();
        for (JsonNode d : get("/delivery", owner).at("/deliveries")) {
            if (d.get("number").asInt() == number) {
                return d.get("id").asText();
            }
        }
        throw new AssertionError("no delivery #" + number);
    }
}
