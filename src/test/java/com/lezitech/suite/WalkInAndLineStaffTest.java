package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Walk-ins on the diary, and changing who did a service on a saved bill. */
class WalkInAndLineStaffTest extends IntegrationTest {

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PlatformTransactionManager txm;

    private String serviceId(String token) {
        for (JsonNode i : get("/items", token).body()) {
            if ("SERVICE".equals(i.get("kind").asText())) {
                return i.get("id").asText();
            }
        }
        throw new AssertionError("The sample salon has a service");
    }

    private int count(String tenant, String sql, Object... args) {
        Integer n = new TransactionTemplate(txm).execute(s -> {
            jdbc.queryForObject("SELECT set_config('app.tenant', ?, true)", String.class, tenant);
            return jdbc.queryForObject(sql, Integer.class, args);
        });
        return n == null ? 0 : n;
    }

    @Test
    void walkInIsArrivedAndSkipsTheClashCheck() {
        JsonNode sa = signup("beauty");
        String owner = token(sa);
        staff(owner, "STYLIST");
        String stylist = userId(owner, "STYLIST");
        String svc = serviceId(owner);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MINUTES);

        Res booked = post("/appointments", owner, Map.of("startsAt", now.toString(), "itemId", svc, "staffId", stylist, "customerName", "Booked"));
        assertThat(booked.status()).as(booked.body().toString()).isEqualTo(200);
        assertThat(booked.at("/status").asText()).isEqualTo("BOOKED");
        Res clash = post("/appointments", owner, Map.of("startsAt", now.toString(), "itemId", svc, "staffId", stylist, "customerName", "Other"));
        assertThat(clash.status()).isEqualTo(409);

        Res walk = post("/appointments", owner, Map.of("walkIn", true, "startsAt", now.plus(30, ChronoUnit.DAYS).toString(),
                "itemId", svc, "staffId", stylist, "customerName", "Walk In", "phone", "0711000111"));
        assertThat(walk.status()).as(walk.body().toString()).isEqualTo(200);
        assertThat(walk.at("/status").asText()).isEqualTo("ARRIVED");
        Instant start = Instant.parse(walk.at("/startsAt").asText());
        assertThat(start).isBetween(now.minus(5, ChronoUnit.MINUTES), now.plus(5, ChronoUnit.MINUTES));

        Res bill = post("/appointments/" + walk.at("/id").asText() + "/checkout", owner, Map.of());
        assertThat(bill.status()).as(bill.body().toString()).isEqualTo(200);
    }

    @Test
    void plateWalkInMakesNoCustomerRow() {
        JsonNode sa = signup("beauty");
        String owner = token(sa);
        String tenant = sa.at("/tenant/id").asText();
        int before = count(tenant, "SELECT count(*) FROM customers");
        Res walk = post("/appointments", owner, Map.of("walkIn", true, "plate", true, "customerName", "KDA 123X", "itemId", serviceId(owner)));
        assertThat(walk.status()).as(walk.body().toString()).isEqualTo(200);
        assertThat(walk.at("/customerName").asText()).isEqualTo("KDA 123X");
        assertThat(walk.at("/customerId").isNull() || walk.at("/customerId").isMissingNode()).isTrue();
        assertThat(count(tenant, "SELECT count(*) FROM customers")).isEqualTo(before);
    }

    private JsonNode openBill(String owner) {
        Res r = post("/orders", owner, Map.of("kind", "SALE", "lines", List.of(Map.of("itemId", serviceId(owner), "qty", 1))));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body();
    }

    @Test
    void lineStaffCanBeSetAndClearedOnAnOpenBillWithoutChangingTheTotal() {
        String owner = token(signup("beauty"));
        staff(owner, "STYLIST");
        String stylist = userId(owner, "STYLIST");
        JsonNode bill = openBill(owner);
        assertThat(bill.at("/status").asText()).isEqualTo("OPEN");
        String orderId = bill.at("/id").asText();
        String lineId = bill.at("/lines/0/id").asText();
        double total = bill.at("/total").asDouble();

        Res set = call("PATCH", "/orders/" + orderId + "/lines/" + lineId, owner, Map.of("staffId", stylist));
        assertThat(set.status()).as(set.body().toString()).isEqualTo(200);
        assertThat(set.at("/lines/0/staffId").asText()).isEqualTo(stylist);
        assertThat(set.at("/total").asDouble()).isEqualTo(total);

        Map<String, Object> clear = new HashMap<>();
        clear.put("staffId", null);
        Res cleared = call("PATCH", "/orders/" + orderId + "/lines/" + lineId, owner, clear);
        assertThat(cleared.status()).as(cleared.body().toString()).isEqualTo(200);
        assertThat(cleared.at("/lines/0/staffId").isNull() || cleared.at("/lines/0/staffId").isMissingNode()).isTrue();
        assertThat(cleared.at("/total").asDouble()).isEqualTo(total);
    }

    @Test
    void lineStaffOnAPaidOrderIsRefused() {
        String owner = token(signup("beauty"));
        staff(owner, "STYLIST");
        String stylist = userId(owner, "STYLIST");
        JsonNode bill = openBill(owner);
        String orderId = bill.at("/id").asText();
        String lineId = bill.at("/lines/0/id").asText();
        Res paid = post("/orders/" + orderId + "/pay", owner, Map.of("payments", List.of(Map.of("method", "CASH", "amount", bill.at("/total").asDouble()))));
        assertThat(paid.status()).as(paid.body().toString()).isEqualTo(200);
        Res r = call("PATCH", "/orders/" + orderId + "/lines/" + lineId, owner, Map.of("staffId", stylist));
        assertThat(r.status()).as(r.body().toString()).isGreaterThanOrEqualTo(400);
    }

    @Test
    void aStylistMayOnlyClaimAnUnclaimedServiceForThemselves() {
        JsonNode sa = signup("beauty");
        String owner = token(sa);
        String stylistToken = staff(owner, "STYLIST");
        // The signed-in stylist's own id (the sample salon may already have another stylist).
        String stylist = get("/auth/me", stylistToken).at("/user/id").asText();
        assertThat(stylist).isNotBlank();
        String ownerId = sa.at("/user/id").asText();
        JsonNode bill = openBill(owner);
        String path = "/orders/" + bill.at("/id").asText() + "/lines/" + bill.at("/lines/0/id").asText();

        // Not for someone else, even on an unclaimed service.
        assertThat(call("PATCH", path, stylistToken, Map.of("staffId", ownerId)).status()).isEqualTo(403);
        // Their own name on an unclaimed service is fine.
        Res mine = call("PATCH", path, stylistToken, Map.of("staffId", stylist));
        assertThat(mine.status()).as(mine.body().toString()).isEqualTo(200);
        // Once someone is on it, the stylist can't move or clear it.
        Map<String, Object> clear = new HashMap<>();
        clear.put("staffId", null);
        assertThat(call("PATCH", path, stylistToken, clear).status()).isEqualTo(403);
        // The front desk (here the owner) can.
        assertThat(call("PATCH", path, owner, clear).status()).isEqualTo(200);
    }

    @Test
    void lineStaffFromAnotherBusinessIsRefused() {
        String owner = token(signup("beauty"));
        String other = token(signup("beauty"));
        staff(other, "STYLIST");
        String stranger = userId(other, "STYLIST");
        JsonNode bill = openBill(owner);
        Res r = call("PATCH", "/orders/" + bill.at("/id").asText() + "/lines/" + bill.at("/lines/0/id").asText(), owner, Map.of("staffId", stranger));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(400);
        assertThat(r.body().toString()).contains("isn't on this business");
    }
}
