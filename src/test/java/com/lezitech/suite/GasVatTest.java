package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Cooking gas refills are zero-rated: older ones at 16% are pointed out, and changed only when a manager taps. */
class GasVatTest extends IntegrationTest {

    private String shop() {
        String email = "gasvat-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        Res r = post("/auth/signup", null, Map.of("businessName", "Gas " + email.substring(7, 13), "sector", "retail", "subSector", "gas-water",
                "name", "Owner", "email", email, "password", "password123", "withSamples", true,
                "setupAnswers", Map.of("water", true, "gas", true, "oil", false)));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return token(r.body());
    }

    private void regime(String owner, String regime) {
        assertThat(call("PUT", "/settings", owner, Map.of("settings", Map.of("tax", Map.of("regime", regime)))).status()).isEqualTo(200);
    }

    private String add(String owner, String name, int rate) {
        Res r = post("/items", owner, Map.of("name", name, "kind", "PRODUCT", "price", 1160, "taxRate", rate, "trackStock", false));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.at("/id").asText();
    }

    private void link(String owner, String itemId, String containerName, String mode) {
        for (JsonNode t : get("/empties", owner).at("/types")) {
            if (t.get("name").asText().equals(containerName)) {
                assertThat(post("/empties/link", owner, Map.of("itemId", itemId, "containerId", t.get("id").asText(), "mode", mode)).status()).isEqualTo(200);
                return;
            }
        }
        throw new AssertionError("no container " + containerName);
    }

    private BigDecimal rate(String owner, String itemId) {
        for (JsonNode i : get("/items", owner).body()) {
            if (i.get("id").asText().equals(itemId)) {
                return i.get("taxRate").decimalValue();
            }
        }
        throw new AssertionError("no item " + itemId);
    }

    private static List<String> ids(JsonNode view) {
        List<String> out = new ArrayList<>();
        view.get("items").forEach(i -> out.add(i.get("id").asText()));
        return out;
    }

    private List<String> stepKeys(String owner) {
        List<String> k = new ArrayList<>();
        get("/first-steps", owner).at("/steps").forEach(x -> k.add(x.get("key").asText()));
        return k;
    }

    private boolean stepDone(String owner) {
        for (JsonNode s : get("/first-steps", owner).at("/steps")) {
            if (s.get("key").asText().equals("gas-vat")) {
                return s.get("done").asBoolean();
            }
        }
        throw new AssertionError("no gas-vat step");
    }

    @Test
    void onlyAVatShopIsToldAndOnlyAboutGasRefills() {
        String owner = shop();
        String loose = add(owner, "13kg gas refill old", 16);
        String linked = add(owner, "Cooking refill small", 16);
        link(owner, linked, "6kg cylinder", "SWAP");
        String water = add(owner, "Water swap bottle", 16);
        link(owner, water, "20L bottle", "SWAP");
        String newOne = add(owner, "New 13kg cylinder with gas extra", 16);

        for (String r : new String[] {"TOT", "NONE"}) {
            regime(owner, r);
            JsonNode v = get("/gas-vat", owner).body();
            assertThat(v.get("vat").asBoolean()).isFalse();
            assertThat(v.get("sellsGas").asBoolean()).isTrue();
            assertThat(v.get("items")).isEmpty();
            assertThat(stepKeys(owner)).doesNotContain("gas-vat");
            assertThat(post("/gas-vat/zero", owner, Map.of("ids", List.of(loose))).status()).isEqualTo(409);
            assertThat(rate(owner, loose)).isEqualByComparingTo("16");
        }

        regime(owner, "VAT");
        JsonNode v = get("/gas-vat", owner).body();
        assertThat(v.get("vat").asBoolean()).isTrue();
        assertThat(ids(v)).containsExactlyInAnyOrder(loose, linked);
        assertThat(stepKeys(owner)).contains("gas-vat");
        assertThat(stepDone(owner)).isFalse();

        // Ids that don't qualify are ignored, whatever is sent.
        Res done = post("/gas-vat/zero", owner, Map.of("ids", List.of(loose, water, newOne, UUID.randomUUID().toString())));
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        assertThat(done.at("/changed").asInt()).isEqualTo(1);
        assertThat(rate(owner, loose)).isEqualByComparingTo("0");
        assertThat(rate(owner, linked)).as("not in the ids shown").isEqualByComparingTo("16");
        assertThat(rate(owner, water)).isEqualByComparingTo("16");
        assertThat(rate(owner, newOne)).isEqualByComparingTo("16");

        post("/gas-vat/zero", owner, Map.of("ids", List.of(linked)));
        assertThat(ids(get("/gas-vat", owner).body())).isEmpty();
        assertThat(stepDone(owner)).isTrue();
        assertThat(get("/activity", owner).body().toString()).contains("13kg gas refill old").contains("16% to 0%");
    }

    @Test
    void onlyTheOwnerOrAManagerAndOnlyTheirOwnShop() {
        String owner = shop();
        regime(owner, "VAT");
        String mine = add(owner, "13kg gas refill old", 16);
        Map<String, Object> body = Map.of("ids", List.of(mine));
        for (String role : new String[] {"CASHIER", "STOREKEEPER", "ACCOUNTANT"}) {
            assertThat(post("/gas-vat/zero", staff(owner, role), body).status()).as(role).isEqualTo(403);
        }

        String other = shop();
        regime(other, "VAT");
        assertThat(post("/gas-vat/zero", other, body).at("/changed").asInt()).isZero();
        assertThat(rate(owner, mine)).isEqualByComparingTo("16");

        assertThat(post("/gas-vat/zero", staff(owner, "MANAGER"), body).at("/changed").asInt()).isEqualTo(1);
        assertThat(rate(owner, mine)).isEqualByComparingTo("0");
    }

    @Test
    void pastSalesKeepTheirOwnRate() {
        String owner = shop();
        regime(owner, "VAT");
        String refill = add(owner, "13kg gas refill old", 16);
        post("/shifts/open", owner, Map.of("openingCash", 0));
        Map<String, Object> sale = Map.of("lines", line(refill, 1), "payments", List.of(Map.of("method", "CASH", "amount", 1160)));
        JsonNode before = post("/orders", owner, sale).body();
        assertThat(before.get("tax").decimalValue()).isEqualByComparingTo("160");

        post("/gas-vat/zero", owner, Map.of("ids", List.of(refill)));
        JsonNode kept = get("/orders/" + before.get("id").asText(), owner).body();
        assertThat(kept.get("tax").decimalValue()).isEqualByComparingTo("160");
        assertThat(kept.at("/lines/0/taxRate").decimalValue()).isEqualByComparingTo("16");
        JsonNode after = post("/orders", owner, sale).body();
        assertThat(after.get("total").decimalValue()).isEqualByComparingTo("1160");
        assertThat(after.get("tax").decimalValue()).isEqualByComparingTo("0");
    }

    @Test
    void aRefillWithSizesStaysAtZeroWhenItIsEditedAfterwards() {
        String owner = shop();
        regime(owner, "VAT");
        String family = add(owner, "Gas refill", 16);
        Res sizes = call("PUT", "/items/" + family + "/variants", owner, Map.of(
                "axes", List.of(Map.of("name", "Size", "values", List.of("6kg", "13kg"))),
                "variants", List.of(Map.of("values", Map.of("Size", "6kg"), "price", 1100), Map.of("values", Map.of("Size", "13kg"), "price", 2400))));
        assertThat(sizes.status()).as(sizes.body().toString()).isEqualTo(200);
        List<String> shown = ids(get("/gas-vat", owner).body());
        assertThat(shown).hasSize(3).contains(family);
        assertThat(post("/gas-vat/zero", owner, Map.of("ids", shown)).at("/changed").asInt()).isEqualTo(3);
        assertThat(ids(get("/gas-vat", owner).body())).isEmpty();
        // Saving the parent again copies its rate onto its sizes: it was set to 0% with them.
        Res saved = call("PUT", "/items/" + family, owner, Map.of("name", "Gas refill", "kind", "PRODUCT", "price", 1160, "taxRate", 0, "trackStock", false));
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(ids(get("/gas-vat", owner).body())).isEmpty();
        for (JsonNode size : get("/items/" + family + "/variants", owner).at("/variants")) {
            assertThat(rate(owner, size.get("id").asText())).isEqualByComparingTo("0");
        }
    }

    @Test
    void pastMonthsShowTheVatCountedOnPaidRefillSalesOnly() {
        String owner = shop();
        regime(owner, "VAT");
        String refill = add(owner, "13kg gas refill old", 16);
        String cylinder = add(owner, "New 13kg cylinder with gas extra", 16);
        String water = add(owner, "Water swap bottle", 16);
        link(owner, water, "20L bottle", "SWAP");
        assertThat(get("/gas-vat/past", owner).at("/months")).isEmpty();
        post("/shifts/open", owner, Map.of("openingCash", 5000));
        for (String item : List.of(refill, cylinder, water)) {
            sell(owner, item, 1, 1160);
        }
        sell(owner, refill, 2, 2320);
        String back = sell(owner, refill, 1, 1160);
        assertThat(post("/orders/" + back + "/refund", owner, Map.of("reason", "Wrong one")).status()).isEqualTo(200);

        String month = java.time.YearMonth.now(java.time.ZoneId.of("Africa/Nairobi")).toString();
        for (int round = 0; round < 2; round++) {
            JsonNode months = get("/gas-vat/past", owner).at("/months");
            assertThat(months).hasSize(1);
            assertThat(months.at("/0/month").asText()).isEqualTo(month);
            assertThat(months.at("/0/sales").decimalValue()).isEqualByComparingTo("3480");
            assertThat(months.at("/0/vat").decimalValue()).isEqualByComparingTo("480");
            // Still there once the refills are at 0%.
            post("/gas-vat/zero", owner, Map.of("ids", List.of(refill)));
        }
        sell(owner, refill, 1, 1160);
        assertThat(get("/gas-vat/past", owner).at("/months/0/sales").decimalValue()).isEqualByComparingTo("3480");

        assertThat(get("/gas-vat/past", staff(owner, "CASHIER")).status()).isEqualTo(403);
        String other = shop();
        regime(other, "VAT");
        assertThat(get("/gas-vat/past", other).at("/months")).isEmpty();
        regime(owner, "TOT");
        assertThat(get("/gas-vat/past", owner).at("/months")).isEmpty();
    }

    private String sell(String owner, String item, int qty, int cash) {
        Res r = post("/orders", owner, Map.of("lines", line(item, qty), "payments", List.of(Map.of("method", "CASH", "amount", cash))));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.at("/id").asText();
    }
}
