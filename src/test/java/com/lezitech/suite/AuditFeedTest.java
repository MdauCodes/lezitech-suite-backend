package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lezitech.suite.support.IntegrationTest;
import com.lezitech.suite.traffic.TrafficController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The control panel's one audit feed: three sources, filters, stable paging, read-only, same permission as the old list. */
class AuditFeedTest extends IntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    String admin(String role) {
        return post("/admin/auth/demo", null, Map.of("role", role)).at("/token").asText();
    }

    /** Changes an item's price so the business log gets an ITEM_PRICE_EDIT. */
    void editPrice(String owner, String itemName, int price) {
        JsonNode it = item(owner, itemName);
        ObjectNode body = it.deepCopy();
        body.put("price", price);
        assertThat(call("PUT", "/items/" + it.get("id").asText(), owner, json.convertValue(body, Map.class)).status()).isEqualTo(200);
    }

    JsonNode feed(String adm, String query) {
        Res r = get("/admin/audit/feed" + (query.isEmpty() ? "" : "?" + query), adm);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body();
    }

    List<String> ids(JsonNode feed) {
        List<String> out = new ArrayList<>();
        feed.get("items").forEach(i -> out.add(i.get("id").asText()));
        return out;
    }

    static String id(JsonNode session) {
        return session.at("/tenant/id").asText();
    }

    @Test
    void businessActivityFromTwoBusinessesAppearsAndTheTenantFilterNarrowsIt() {
        String adm = admin("ADMIN");
        JsonNode a = signup("retail");
        JsonNode b = signup("retail");
        editPrice(token(a), "Sugar", 233);
        editPrice(token(b), "Sugar", 244);

        JsonNode all = feed(adm, "source=BUSINESS&kind=ITEM_PRICE_EDIT&size=200");
        Set<String> businesses = new HashSet<>();
        all.get("items").forEach(i -> businesses.add(i.at("/business/id").asText()));
        assertThat(businesses).contains(id(a), id(b));
        JsonNode first = all.get("items").get(0);
        assertThat(first.get("source").asText()).isEqualTo("BUSINESS");
        assertThat(first.get("id").asText()).startsWith("B-");
        assertThat(first.get("label").asText()).isEqualTo("Item price edited");
        assertThat(first.get("summary").asText()).contains("Sugar");

        JsonNode onlyA = feed(adm, "tenantId=" + id(a) + "&source=BUSINESS&size=200");
        assertThat(onlyA.get("items")).isNotEmpty();
        onlyA.get("items").forEach(i -> assertThat(i.at("/business/id").asText()).isEqualTo(id(a)));
    }

    @Test
    void severityAndKindFiltersWork() {
        String adm = admin("ADMIN");
        JsonNode a = signup("retail");
        editPrice(token(a), "Sugar", 300);   // raise: INFO
        editPrice(token(a), "Sugar", 120);   // cut: NOTICE
        String t = id(a);

        JsonNode notice = feed(adm, "tenantId=" + t + "&severity=NOTICE");
        assertThat(notice.get("items")).isNotEmpty();
        notice.get("items").forEach(i -> {
            assertThat(i.get("source").asText()).isEqualTo("BUSINESS");
            assertThat(i.get("severity").asText()).isEqualTo("NOTICE");
        });
        JsonNode info = feed(adm, "tenantId=" + t + "&severity=INFO");
        info.get("items").forEach(i -> assertThat(i.get("severity").asText()).isEqualTo("INFO"));
        assertThat(info.get("items")).isNotEmpty();

        JsonNode byKind = feed(adm, "tenantId=" + t + "&kind=ITEM_PRICE_EDIT");
        assertThat(byKind.get("items")).hasSize(2);
        byKind.get("items").forEach(i -> assertThat(i.get("kind").asText()).isEqualTo("ITEM_PRICE_EDIT"));
        assertThat(feed(adm, "tenantId=" + t + "&kind=VOID").get("items")).isEmpty();

        // A control kind finds only control entries; a person filter and text search narrow further.
        post("/admin/tenants/" + t + "/note", adm, Map.of("note", "Called the owner about zebra stripes"));
        JsonNode notes = feed(adm, "tenantId=" + t + "&kind=workspace.note");
        assertThat(notes.get("items")).hasSize(1);
        JsonNode n = notes.get("items").get(0);
        assertThat(n.get("source").asText()).isEqualTo("CONTROL");
        assertThat(n.get("id").asText()).startsWith("C-");
        assertThat(n.get("label").asText()).isEqualTo("Added a note to a business");
        assertThat(n.get("severity").isNull()).isTrue();
        assertThat(feed(adm, "tenantId=" + t + "&q=ZEBRA").get("items")).hasSize(1);
        assertThat(feed(adm, "tenantId=" + t + "&q=%25%25").get("items")).isEmpty();   // % is text, not a wildcard
        assertThat(feed(adm, "tenantId=" + t + "&source=BUSINESS&q=sugar").get("items")).hasSize(2);
        String today = java.time.LocalDate.now(java.time.ZoneId.of("Africa/Nairobi")).toString();
        assertThat(feed(adm, "tenantId=" + t + "&from=" + today + "&to=" + today).get("items")).isNotEmpty();
        assertThat(feed(adm, "tenantId=" + t + "&to=2020-01-01").get("items")).isEmpty();
        assertThat(get("/admin/audit/feed?severity=LOUD", adm).status()).isEqualTo(400);
    }

    @Test
    void websiteVisitAndSignupAppearAsOneFeed() throws Exception {
        String adm = admin("ADMIN");
        TrafficController.PER_CLIENT.clear();
        String path = "/pricing-" + UUID.randomUUID().toString().substring(0, 6);
        Map<String, Object> view = Map.of("site", "website", "path", path, "device", "phone", "visitor", UUID.randomUUID().toString(),
                "first", true, "gclid", true);
        int status = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/public/visit"))
                .header("Content-Type", "application/json").header("User-Agent", TrafficTest.PHONE)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(view))).build(), java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
        assertThat(status).isEqualTo(204);
        JsonNode s = signup("retail");

        JsonNode web = feed(adm, "source=WEBSITE&q=" + path);
        assertThat(web.get("items")).hasSize(1);
        JsonNode v = web.get("items").get(0);
        assertThat(v.get("kind").asText()).isEqualTo("VISIT");
        assertThat(v.get("id").asText()).startsWith("W-visit-");
        assertThat(v.get("summary").asText()).isEqualTo("Opened " + path + " from Google ad, phone, first visit");
        assertThat(v.get("business").isNull()).isTrue();
        assertThat(v.get("severity").isNull()).isTrue();

        JsonNode signups = feed(adm, "source=WEBSITE&kind=SIGNUP&tenantId=" + id(s));
        assertThat(signups.get("items")).hasSize(1);
        assertThat(signups.get("items").get(0).get("summary").asText()).startsWith("Signed up: ").contains("came from");
        assertThat(signups.get("items").get(0).at("/business/id").asText()).isEqualTo(id(s));

        // A message and a setup request show too.
        jdbc.update("INSERT INTO team_messages (kind, message, contact_name) VALUES ('QUESTION', 'Do you do quartz?', 'Wanjiru Quartz')");
        jdbc.update("INSERT INTO setup_requests (business_name, contact_name, phone) VALUES ('Quartz Cafe', 'Wanjiru Quartz', '0700000000')");
        JsonNode both = feed(adm, "source=WEBSITE&who=wanjiru%20quartz");
        assertThat(both.get("items")).hasSize(2);
        Set<String> kinds = new HashSet<>();
        both.get("items").forEach(i -> kinds.add(i.get("kind").asText() + ":" + i.get("summary").asText()));
        assertThat(kinds).containsExactlyInAnyOrder("CONTACT:Sent a message", "SETUP_REQUEST:Asked to be set up: Quartz Cafe");

        // A normal sign-in is plain words, never a dotted code.
        JsonNode kindsList = get("/admin/audit/kinds", adm).body().get("kinds");
        Set<String> sources = new HashSet<>();
        kindsList.forEach(k -> {
            sources.add(k.get("source").asText());
            assertThat(k.get("label").asText()).doesNotContain(".").doesNotContain("_").doesNotContain("–").doesNotContain("—");
        });
        assertThat(sources).containsExactlyInAnyOrder("CONTROL", "BUSINESS", "WEBSITE");
    }

    @Test
    void pagingIsStableAcrossSourcesWithNoRepeats() {
        String adm = admin("ADMIN");
        JsonNode a = signup("retail");
        String t = id(a);
        editPrice(token(a), "Sugar", 301);
        editPrice(token(a), "Sugar", 302);
        post("/admin/tenants/" + t + "/note", adm, Map.of("note", "page test"));
        editPrice(token(a), "Sugar", 303);

        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            JsonNode page = feed(adm, "tenantId=" + t + "&size=2" + (cursor == null ? "" : "&cursor=" + cursor));
            assertThat(page.get("items").size()).isLessThanOrEqualTo(2);
            seen.addAll(ids(page));
            cursor = page.get("next").isNull() ? null : page.get("next").asText();
            pages++;
        } while (cursor != null && pages < 20);
        assertThat(seen).doesNotHaveDuplicates();
        assertThat(pages).isGreaterThanOrEqualTo(3);
        assertThat(seen).hasSameSizeAs(ids(feed(adm, "tenantId=" + t + "&size=200")));
        assertThat(seen).isEqualTo(ids(feed(adm, "tenantId=" + t + "&size=200")));
        assertThat(seen.stream().filter(x -> x.startsWith("C-")).count()).isEqualTo(1);
        assertThat(seen.stream().filter(x -> x.startsWith("B-")).count()).isEqualTo(3);
        assertThat(seen.stream().filter(x -> x.startsWith("W-signup-")).count()).isEqualTo(1);
    }

    @Test
    void permissionMatchesTheExistingAuditList() {
        for (String role : List.of("ADMIN", "SUPPORT", "SALES", "DEVELOPER", "SUPERADMIN")) {
            String tok = admin(role);
            assertThat(get("/admin/audit/feed", tok).status()).as(role).isEqualTo(get("/admin/audit", tok).status());
            assertThat(get("/admin/audit/kinds", tok).status()).as(role).isEqualTo(get("/admin/audit", tok).status());
        }
        assertThat(get("/admin/audit/feed", null).status()).isEqualTo(get("/admin/audit", null).status());
        String owner = token(signup("retail"));
        int old = get("/admin/audit", owner).status();
        assertThat(old).isIn(401, 403);
        assertThat(get("/admin/audit/feed", owner).status()).isEqualTo(old);
        assertThat(get("/admin/audit/kinds", owner).status()).isEqualTo(old);
        // Read-only: nothing but GET exists.
        assertThat(call("POST", "/admin/audit/feed", admin("ADMIN"), Map.of()).status()).isGreaterThanOrEqualTo(400);
        assertThat(call("DELETE", "/admin/audit/feed", admin("ADMIN"), null).status()).isGreaterThanOrEqualTo(400);
    }

    @Test
    void eachTeamRoleSeesOnlyWhatItCanAlreadySeeElsewhere() {
        // Inside businesses: only roles that may open a business as support. Website visitors: only roles that see traffic.
        Map<String, String> expect = Map.of("ADMIN", "[\"CONTROL\",\"BUSINESS\",\"WEBSITE\"]", "SUPPORT", "[\"CONTROL\",\"BUSINESS\"]",
                "SALES", "[\"CONTROL\",\"WEBSITE\"]", "DEVELOPER", "[\"CONTROL\",\"BUSINESS\"]");
        expect.forEach((role, sources) -> {
            String tok = admin(role);
            assertThat(get("/admin/audit/kinds", tok).at("/sources").toString()).as(role).isEqualTo(sources);
            for (JsonNode it : get("/admin/audit/feed?size=200", tok).body().get("items")) {
                assertThat(sources).as(role).contains(it.get("source").asText());
            }
            // Asking for a source it may not see gives nothing, never the rows.
            if (!sources.contains("BUSINESS")) {
                assertThat(get("/admin/audit/feed?source=BUSINESS", tok).body().get("items").size()).as(role).isZero();
            }
            if (!sources.contains("WEBSITE")) {
                assertThat(get("/admin/audit/feed?source=WEBSITE", tok).body().get("items").size()).as(role).isZero();
            }
        });
        assertThat(get("/admin/audit/feed?to=999999-01-01", admin("ADMIN")).status()).isEqualTo(400);
    }

    @Test
    void aBusinessStillSeesOnlyItsOwnActivityAndTheOversightRoleDoesNotLeak() {
        JsonNode a = signup("retail");
        JsonNode b = signup("retail");
        editPrice(token(a), "Sugar", 410);
        editPrice(token(b), "Sugar", 420);
        // Run the feed first so the oversight role has been used on a pooled connection.
        feed(admin("ADMIN"), "source=BUSINESS&size=200");

        for (JsonNode s : List.of(a, b)) {
            JsonNode entries = get("/activity", token(s)).body().get("entries");
            assertThat(entries).isNotEmpty();
            entries.forEach(e -> assertThat(e.get("tenantId").asText()).isEqualTo(id(s)));
        }
        // Outside the feed's transaction the app is still the plain role, and with no business set it sees nothing.
        assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("suite_app");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM activity_log", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = 'suite_oversight'", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT rolcanlogin FROM pg_roles WHERE rolname = 'suite_oversight'", Boolean.class)).isFalse();
    }
}
