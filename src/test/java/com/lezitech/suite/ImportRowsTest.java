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
        for (JsonNode i : get("/items?all=true&families=true", owner).body()) {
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
    }

    @Test
    void aSalonsListIsServicesAndAShopsIsProducts() {
        String salon = token(signup("beauty"));
        rows(salon, Map.of("name", "Zz Braids", "price", "KES 1,500/="), Map.of("name", "Zz Shampoo", "price", 600, "stock", 8));
        assertThat(named(salon, "Zz Braids").at("/kind").asText()).isEqualTo("SERVICE");
        assertThat(named(salon, "Zz Braids").at("/trackStock").asBoolean()).isFalse();
        assertThat(named(salon, "Zz Shampoo").at("/kind").asText()).isEqualTo("PRODUCT");
        String shop = token(signup("retail"));
        rows(shop, Map.of("name", "Zz Rice", "price", 180));
        assertThat(named(shop, "Zz Rice").at("/kind").asText()).isEqualTo("PRODUCT");
        assertThat(named(shop, "Zz Rice").at("/trackStock").asBoolean()).isTrue();
    }
}
