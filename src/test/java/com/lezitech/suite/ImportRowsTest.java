package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** One bad row never cancels an import, and new items are the kind that business normally adds. */
class ImportRowsTest extends IntegrationTest {

    private Res rows(String owner, Map<?, ?>... rows) {
        Res r = post("/items/import", owner, Map.of("rows", List.of(rows)));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r;
    }

    private JsonNode named(String owner, String name) {
        for (JsonNode i : get("/items?all=true&families=true&kitchen=true", owner).body()) {
            if (name.equals(i.at("/name").asText())) {
                return i;
            }
        }
        return null;
    }

    @Test
    void pricesAsTextAreReadAndOnlyTheBadRowIsLeftOut() {
        String owner = token(signup("retail"));
        Res r = rows(owner,
                Map.of("name", "Zz Sugar", "price", "KES 210/=", "cost", "Ksh. 1,185.50", "stock", "12 pcs"),
                Map.of("name", "Zz Sweets", "category", "Zz Only Here", "price", "2 for 50"),
                Map.of("name", "Zz Gum", "category", "Zz Only Here", "price", 5),
                Map.of("name", "Zz Below", "price", "-20"),
                Map.of("name", "Zz Long", "price", 20, "unit", "a very long way of saying piece"),
                Map.of("name", "Zz Salt", "price", "-", "stock", 3));
        assertThat(r.at("/created").asInt()).isEqualTo(3);
        assertThat(r.at("/skipped").asInt()).isEqualTo(3);
        assertThat(r.at("/rowProblems/0").asText()).isEqualTo("Zz Sweets: we can't read its selling price, \"2 for 50\"");
        assertThat(r.at("/rowProblems/1").asText()).contains("Zz Below").contains("below zero");
        assertThat(r.at("/rowProblems/2").asText()).contains("Zz Long").contains("too long");
        JsonNode sugar = named(owner, "Zz Sugar");
        assertThat(sugar.at("/price").asDouble()).isEqualTo(210);
        assertThat(sugar.at("/cost").asDouble()).isEqualTo(1185.5);
        assertThat(sugar.at("/onHand").asDouble()).isEqualTo(12);
        assertThat(named(owner, "Zz Gum").at("/categoryName").asText()).isEqualTo("Zz Only Here");
        assertThat(named(owner, "Zz Sweets")).isNull();
    }

    @Test
    void fiftyKilosAreNotFiftyBags() {
        String owner = token(signup("retail"));
        Res r = rows(owner, Map.of("name", "Zz Cement", "price", 800, "unit", "bag", "stock", 4), Map.of("name", "Zz Beans", "price", "KES 120 per kg", "stock", 30),
                Map.of("group", "Zz Maize", "size", "Big", "price", 4000, "unit", "bag", "stock", 2), Map.of("group", "Zz Rice", "size", "Long", "price", "150 per kg", "stock", "9 kg"));
        assertThat(r.at("/skipped").asInt()).isZero();
        assertThat(named(owner, "Zz Beans").at("/unit").asText()).isEqualTo("kg");
        r = rows(owner, Map.of("name", "Zz Cement", "stock", "50 kg"), Map.of("name", "Zz Beans", "stock", "25 kgs"), Map.of("group", "Zz Maize", "size", "Big", "stock", "90 kg"));
        assertThat(r.at("/skipped").asInt()).isEqualTo(2);
        assertThat(named(owner, "Zz Rice Long").at("/unit").asText()).isEqualTo("kg");
        assertThat(r.at("/rowProblems/0").asText()).isEqualTo("Zz Cement: its number you have says \"50 kg\", but it is sold by the bag");
        assertThat(named(owner, "Zz Cement").at("/onHand").asDouble()).isEqualTo(4);
        assertThat(named(owner, "Zz Beans").at("/onHand").asDouble()).isEqualTo(25);
    }

    @Test
    void newSizesAreAddedNotChanged() {
        String owner = token(signup("retail"));
        Map<?, ?> one = Map.of("group", "Zz Oil", "size", "1L", "price", 350), two = Map.of("group", "Zz Oil", "size", "2L", "price", 680);
        Res r = rows(owner, one, two, Map.of("name", "Zz Plain", "price", 20));
        assertThat(r.at("/created").asInt()).isEqualTo(3);
        assertThat(r.at("/updated").asInt()).isZero();
        r = rows(owner, one, Map.of("group", "Zz Oil", "size", "5L", "price", 1600));
        assertThat(r.at("/created").asInt()).isEqualTo(1);
        assertThat(r.at("/updated").asInt()).isEqualTo(1);
    }

    @Test
    void theDescriptionIsKeptUnlessItIsChanged() {
        String owner = token(signup("retail"));
        rows(owner, Map.of("name", "Zz Honey", "price", 500, "description", "From Baringo, in a glass jar"), Map.of("group", "Zz Oil", "size", "1L", "price", 350, "description", "Sunflower"));
        JsonNode honey = named(owner, "Zz Honey");
        assertThat(honey.at("/description").asText()).isEqualTo("From Baringo, in a glass jar");
        assertThat(named(owner, "Zz Oil 1L").at("/description").asText()).isEqualTo("Sunflower");
        rows(owner, Map.of("name", "Zz Honey", "price", 550));
        assertThat(named(owner, "Zz Honey").at("/description").asText()).isEqualTo("From Baringo, in a glass jar");
        // An older page saves without the description: it stays. Saving it empty takes it away.
        String path = "/items/" + honey.at("/id").asText();
        call("PUT", path, owner, Map.of("name", "Zz Honey", "price", 560));
        assertThat(named(owner, "Zz Honey").at("/description").asText()).isEqualTo("From Baringo, in a glass jar");
        call("PUT", path, owner, Map.of("name", "Zz Honey", "price", 560, "description", " "));
        assertThat(named(owner, "Zz Honey").at("/description").isNull()).isTrue();
        Res r = rows(owner, Map.of("name", "Zz Long", "price", 5, "description", "a".repeat(1001)));
        assertThat(r.at("/rowProblems/0").asText()).contains("description is too long");
    }

    @Test
    void aRowTheDatabaseRefusesIsUndoneAndTheRestGoIn() {
        String owner = token(signup("retail"));
        Res r = rows(owner,
                Map.of("name", "Zz Deep", "price", 10, "category", "c".repeat(400)),
                Map.of("name", "Zz After", "category", "Zz New", "price", 30));
        assertThat(r.at("/created").asInt()).isEqualTo(1);
        assertThat(r.at("/skipped").asInt()).isEqualTo(1);
        assertThat(named(owner, "Zz Deep")).isNull();
        assertThat(named(owner, "Zz After").at("/categoryName").asText()).isEqualTo("Zz New");
    }

    @Test
    void aNameMatchWinsOverABarcodeMatchOnAnotherProduct() {
        String owner = token(signup("retail"));
        rows(owner, Map.of("name", "Zz Match A", "price", 10), Map.of("name", "Zz Match B", "price", 20, "barcode", "6001234500099"));
        // The row is A by name and B by barcode: A is the one it lands on (it cannot take B's barcode, so it is named and left out), and B is never touched.
        Res r = rows(owner, Map.of("name", " zz match a ", "price", 55, "barcode", "6001234500099"), Map.of("name", "Zz Match A", "price", 66));
        assertThat(r.at("/skipped").asInt()).isEqualTo(1);
        assertThat(r.at("/rowProblems/0").asText()).containsIgnoringCase("zz match a");
        assertThat(named(owner, "Zz Match A").at("/price").asDouble()).isEqualTo(66);
        assertThat(named(owner, "Zz Match B").at("/price").asDouble()).isEqualTo(20);
    }

    @Test
    void aMenuIsNotCountedAsStockButItsSodasAre() {
        String owner = token(signup("restaurant"));
        rows(owner, Map.of("name", "Zz Pilau", "price", 250, "stock", 0), Map.of("name", "Zz Soda", "price", 80, "stock", 24),
                Map.of("group", "Zz Pizza", "size", "Large", "price", 1200), Map.of("group", "Zz Juice", "size", "Small", "price", 100, "stock", 0),
                Map.of("group", "Zz Juice", "size", "Big", "price", 150, "stock", 6), Map.of("name", "Zz Said", "price", 50, "kind", "product"));
        assertThat(named(owner, "Zz Pilau").at("/kind").asText()).isEqualTo("MENU");
        assertThat(named(owner, "Zz Pilau").at("/trackStock").asBoolean()).isFalse();
        assertThat(named(owner, "Zz Soda").at("/kind").asText()).isEqualTo("PRODUCT");
        assertThat(named(owner, "Zz Soda").at("/trackStock").asBoolean()).isTrue();
        assertThat(named(owner, "Zz Soda").at("/onHand").asDouble()).isEqualTo(24);
        assertThat(named(owner, "Zz Pizza Large").at("/kind").asText()).isEqualTo("MENU");
        assertThat(named(owner, "Zz Pizza Large").at("/trackStock").asBoolean()).isFalse();
        assertThat(named(owner, "Zz Juice Small").at("/trackStock").asBoolean()).isTrue();
        assertThat(named(owner, "Zz Said").at("/kind").asText()).isEqualTo("PRODUCT");
        // Importing again changes the price, never the kind.
        rows(owner, Map.of("name", "Zz Pilau", "price", 300, "stock", 5));
        assertThat(named(owner, "Zz Pilau").at("/kind").asText()).isEqualTo("MENU");
        assertThat(named(owner, "Zz Pilau").at("/price").asDouble()).isEqualTo(300);
        // It was given a number, so it is counted from here.
        assertThat(named(owner, "Zz Pilau").at("/trackStock").asBoolean()).isTrue();
        assertThat(named(owner, "Zz Pilau").at("/onHand").asDouble()).isEqualTo(5);
        rows(owner, Map.of("name", "Zz Flour", "price", 0, "kind", "ingredient"));
        assertThat(named(owner, "Zz Flour").at("/trackStock").asBoolean()).isTrue();
    }

    @Test
    void aSalonsListIsServicesAndAShopsIsProducts() {
        String salon = token(signup("beauty"));
        rows(salon, Map.of("name", "Zz Braids", "price", "KES 1,500/="), Map.of("name", "Zz Shampoo", "price", 600, "stock", 8));
        assertThat(named(salon, "Zz Braids").at("/kind").asText()).isEqualTo("SERVICE");
        assertThat(named(salon, "Zz Braids").at("/trackStock").asBoolean()).isFalse();
        assertThat(named(salon, "Zz Shampoo").at("/kind").asText()).isEqualTo("PRODUCT");
        String email = "owner-" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        Res up = post("/auth/signup", null, Map.of("businessName", "Cosmetics " + email.substring(6, 10), "sector", "beauty", "subSector", "cosmetics",
                "name", "Owner", "email", email, "password", "password123"));
        assertThat(up.status()).as(up.body().toString()).isEqualTo(200);
        String cosmetics = token(up.body());
        rows(cosmetics, Map.of("name", "Zz Lipstick", "price", 450));
        assertThat(named(cosmetics, "Zz Lipstick").at("/kind").asText()).isEqualTo("PRODUCT");
        assertThat(named(cosmetics, "Zz Lipstick").at("/trackStock").asBoolean()).isTrue();
        String shop = token(signup("retail"));
        rows(shop, Map.of("name", "Zz Rice", "price", 180));
        assertThat(named(shop, "Zz Rice").at("/kind").asText()).isEqualTo("PRODUCT");
        assertThat(named(shop, "Zz Rice").at("/trackStock").asBoolean()).isTrue();
    }

    @Test
    void vatPercentIsReadFromTheSheet() {
        String owner = token(signup("retail"));
        Res r = rows(owner,
                Map.of("name", "Zz V16", "price", 10, "taxRate", "16%"),
                Map.of("name", "Zz V8", "price", 10, "taxRate", 8),
                Map.of("name", "Zz VEx", "price", 10, "taxRate", "Zero rated"),
                Map.of("name", "Zz VE", "price", 10, "taxRate", "E"),
                Map.of("name", "Zz VZero", "price", 10, "taxRate", 0),
                Map.of("name", "Zz VDefault", "price", 10),
                Map.of("name", "Zz VBad", "price", 10, "taxRate", "sixteen"),
                Map.of("name", "Zz VBig", "price", 10, "taxRate", 150));
        assertThat(r.at("/created").asInt()).isEqualTo(6);
        assertThat(r.at("/skipped").asInt()).isEqualTo(2);
        assertThat(r.at("/rowProblems/0").asText()).isEqualTo("Zz VBad: we can't read its VAT percent, \"sixteen\"");
        assertThat(r.at("/rowProblems/1").asText()).isEqualTo("Zz VBig: its VAT percent, \"150\", must be between 0 and 100");
        assertThat(named(owner, "Zz V8").at("/taxRate").asDouble()).isEqualTo(8);
        assertThat(named(owner, "Zz VEx").at("/taxRate").asDouble()).isZero();
        assertThat(named(owner, "Zz VE").at("/taxRate").asDouble()).isZero();
        assertThat(named(owner, "Zz VZero").at("/taxRate").asDouble()).isZero();
        assertThat(named(owner, "Zz VDefault").at("/taxRate").asDouble()).isEqualTo(16);
        rows(owner, Map.of("name", "Zz V8", "price", 12), Map.of("name", "Zz VDefault", "taxRate", "exempt"));
        assertThat(named(owner, "Zz V8").at("/taxRate").asDouble()).isEqualTo(8);
        assertThat(named(owner, "Zz VDefault").at("/taxRate").asDouble()).isZero();
    }

    @Test
    void customerCreditLimitsAsTextAreReadAndOnlyTheBadRowIsLeftOut() {
        String owner = token(signup("retail"));
        Res r = post("/customers/import", owner, Map.of("rows", List.of(
                Map.of("name", "Zz Wanjiru", "creditLimit", "KES 5,000"),
                Map.of("name", "Zz Otieno", "creditLimit", "lots"),
                Map.of("name", "Zz Achieng", "creditLimit", "-5"),
                Map.of("name", "Zz Kamau"))));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        assertThat(r.at("/created").asInt()).isEqualTo(2);
        assertThat(r.at("/skipped").asInt()).isEqualTo(2);
        assertThat(r.at("/rowProblems/0").asText()).isEqualTo("Zz Otieno: we can't read its credit limit, \"lots\"");
        assertThat(r.at("/rowProblems/1").asText()).isEqualTo("Zz Achieng: its credit limit is below zero");
        JsonNode wanjiru = null;
        for (JsonNode c : get("/customers", owner).body()) {
            if ("Zz Wanjiru".equals(c.at("/name").asText())) {
                wanjiru = c;
            }
        }
        assertThat(wanjiru).isNotNull();
        assertThat(wanjiru.at("/creditLimit").asDouble()).isEqualTo(5000);
    }
}
