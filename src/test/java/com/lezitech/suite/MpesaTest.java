package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** M-Pesa prompts and till payments, using the built-in simulator in place of Safaricom. */
class MpesaTest extends IntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    private JsonNode waitFor(String requestId, String token) throws InterruptedException {
        JsonNode s = null;
        for (int i = 0; i < 50; i++) {
            s = get("/mpesa/requests/" + requestId, token).body();
            if (!"PENDING".equals(s.get("status").asText())) {
                return s;
            }
            Thread.sleep(100);
        }
        return s;
    }

    private String openSale(String token, String itemId) {
        Res r = post("/orders", token, Map.of("lines", line(itemId, 1)));
        assertThat(r.status()).isEqualTo(200);
        return r.at("/id").asText();
    }

    /** payments has row-level security, so count through the API as the workspace sees it. */
    private int payments(String token, String orderId) {
        return get("/orders/" + orderId, token).at("/payments").size();
    }

    @Test
    void promptPaysTheSaleExactlyOnceEvenIfSafaricomCallsTwice() throws Exception {
        String owner = token(signup("retail"));
        String cashier = staff(owner, "CASHIER");
        post("/shifts/open", cashier, Map.of("openingCash", 0));
        String order = openSale(cashier, item(owner, "Sugar").get("id").asText());

        Res start = post("/mpesa/stk", cashier, Map.of("orderId", order, "phone", "0712 345 678"));
        assertThat(start.status()).isEqualTo(200);
        assertThat(start.at("/status").asText()).isEqualTo("PENDING");
        assertThat(start.at("/phone").asText()).isEqualTo("254712345678");

        JsonNode done = waitFor(start.at("/id").asText(), cashier);
        assertThat(done.get("status").asText()).isEqualTo("PAID");
        assertThat(done.get("receipt").asText()).startsWith("SIM");
        assertThat(get("/orders/" + order, cashier).at("/status").asText()).isEqualTo("PAID");
        assertThat(payments(cashier, order)).isEqualTo(1);

        JsonNode sale = get("/orders/" + order, owner).body();
        String slug = jdbc.queryForObject("select slug from tenants where id=(select tenant_id from mpesa_requests where id=?::uuid)", String.class, start.at("/id").asText());
        JsonNode proof = get("/public/receipts/" + slug + "/" + sale.path("receiptKey").asText(), null).body();
        assertThat(proof.path("status").asText()).isEqualTo("PAID");
        assertThat(proof.path("number")).isEqualTo(sale.path("number"));
        assertThat(get("/orders?q=" + done.path("receipt").asText(), owner).body().size()).isEqualTo(1);
        JsonNode event = get("/activity?kind=MPESA_AUTO", owner).body().path("entries").get(0);
        assertThat(event.path("summary").asText()).contains(done.path("receipt").asText());
        assertThat(event.path("approvedBy").asText("")).isEmpty();
        assertThat(get("/activity?kind=MPESA_MANUAL", owner).body().path("entries").size()).isZero();

        // Safaricom retries the same callback: nothing new is recorded.
        Map<String, Object> r = jdbc.queryForMap("SELECT callback_token, checkout_request_id FROM mpesa_requests WHERE id = ?::uuid", start.at("/id").asText());
        Map<String, Object> cb = Map.of("Body", Map.of("stkCallback", Map.of("CheckoutRequestID", r.get("checkout_request_id"), "ResultCode", 0,
                "CallbackMetadata", Map.of("Item", List.of(Map.of("Name", "Amount", "Value", 190), Map.of("Name", "MpesaReceiptNumber", "Value", "AGAIN1"))))));
        assertThat(post("/public/mpesa/stk/" + r.get("callback_token"), null, cb).status()).isEqualTo(200);
        assertThat(payments(cashier, order)).isEqualTo(1);
    }

    @Test
    void customerCancellingLeavesTheSaleOpen() throws Exception {
        String owner = token(signup("retail"));
        String order = openSale(owner, item(owner, "Sugar").get("id").asText());
        Res start = post("/mpesa/stk", owner, Map.of("orderId", order, "phone", "0712349999"));
        assertThat(waitFor(start.at("/id").asText(), owner).get("status").asText()).isEqualTo("CANCELLED");
        assertThat(get("/orders/" + order, owner).at("/status").asText()).isEqualTo("OPEN");
        assertThat(payments(owner, order)).isZero();
    }

    @Test
    void madeUpCallbacksAreIgnored() {
        String owner = token(signup("retail"));
        String order = openSale(owner, item(owner, "Sugar").get("id").asText());
        Res start = post("/mpesa/stk", owner, Map.of("orderId", order, "phone", "0712345678"));
        String token = jdbc.queryForObject("SELECT callback_token FROM mpesa_requests WHERE id = ?::uuid", String.class, start.at("/id").asText());
        Map<String, Object> forged = Map.of("Body", Map.of("stkCallback", Map.of("CheckoutRequestID", "ws_CO_FAKE", "ResultCode", 0,
                "CallbackMetadata", Map.of("Item", List.of(Map.of("Name", "Amount", "Value", 999999), Map.of("Name", "MpesaReceiptNumber", "Value", "FAKE"))))));
        // Wrong token, then right token with someone else's checkout id.
        post("/public/mpesa/stk/not-a-real-token", null, forged);
        post("/public/mpesa/stk/" + token, null, forged);
        String receipt = jdbc.queryForObject("SELECT coalesce(receipt, '') FROM mpesa_requests WHERE id = ?::uuid", String.class, start.at("/id").asText());
        assertThat(receipt).isNotEqualTo("FAKE");
        // Asking for more than is due is refused up front.
        assertThat(post("/mpesa/stk", owner, Map.of("orderId", order, "phone", "0712345678", "amount", 999999)).status()).isEqualTo(400);
        assertThat(post("/mpesa/stk", owner, Map.of("orderId", order, "phone", "12345")).status()).isEqualTo(400);
    }

    @Test
    void payingForAPlanByMpesaSwitchesItOn() throws Exception {
        JsonNode session = signup("retail");
        String owner = token(session);
        Res start = post("/billing/mpesa", owner, Map.of("plan", "GROWTH", "cycle", "MONTHLY", "phone", "0722000111"));
        assertThat(start.status()).isEqualTo(200);
        assertThat(start.at("/amount").decimalValue()).isEqualByComparingTo("4500");
        assertThat(waitFor(start.at("/id").asText(), owner).get("status").asText()).isEqualTo("PAID");
        Map<String, Object> t = jdbc.queryForMap("SELECT t.status, t.plan, r.paid_via FROM tenants t JOIN subscription_requests r ON r.tenant_id = t.id WHERE r.id = ?::uuid",
                start.at("/subscriptionRequestId").asText());
        assertThat(t.get("status")).isEqualTo("ACTIVE");
        assertThat(t.get("plan")).isEqualTo("GROWTH");
        assertThat(t.get("paid_via")).isEqualTo("MPESA");
        // Only the owner can buy a plan.
        String cashier = staff(owner, "CASHIER");
        assertThat(post("/billing/mpesa", cashier, Map.of("plan", "PRO", "phone", "0722000111")).status()).isEqualTo(403);
    }

    @Test
    void tillPaymentsMatchByOrderNumberOrWaitForStaff() {
        String owner = token(signup("retail"));
        String till = String.valueOf(600000 + (int) (Math.random() * 99999));
        assertThat(call("PUT", "/settings", owner, Map.of("settings", Map.of("mpesaTill", till))).status()).isEqualTo(200);
        String sugar = item(owner, "Sugar").get("id").asText();
        String order = openSale(owner, sugar);
        int number = get("/orders/" + order, owner).at("/number").asInt();
        String total = get("/orders/" + order, owner).at("/total").asText();

        // Wrong secret in the URL: refused.
        assertThat(post("/public/mpesa/c2b/wrong/confirmation", null, Map.of("TransID", "X1")).status()).isEqualTo(404);

        // Customer typed the sale number as the account: it pays the sale.
        String trans = "TC" + System.nanoTime();
        post("/public/mpesa/c2b/test-c2b-secret/confirmation", null, Map.of("TransID", trans, "TransAmount", total,
                "BusinessShortCode", till, "BillRefNumber", "#" + number, "MSISDN", "254712345678", "FirstName", "Jane"));
        assertThat(get("/orders/" + order, owner).at("/status").asText()).isEqualTo("PAID");
        // Delivered twice: still one payment.
        post("/public/mpesa/c2b/test-c2b-secret/confirmation", null, Map.of("TransID", trans, "TransAmount", total,
                "BusinessShortCode", till, "BillRefNumber", "#" + number));
        assertThat(payments(owner, order)).isEqualTo(1);

        // No usable account number: it waits in the list and staff put it on a sale.
        String order2 = openSale(owner, sugar);
        post("/public/mpesa/c2b/test-c2b-secret/confirmation", null, Map.of("TransID", "TD" + System.nanoTime(), "TransAmount", total,
                "BusinessShortCode", till, "BillRefNumber", "shop"));
        JsonNode waiting = get("/mpesa/till-payments", owner).body();
        assertThat(waiting).hasSize(1);
        Res applied = post("/mpesa/till-payments/" + waiting.get(0).get("id").asText() + "/apply", owner, Map.of("orderId", order2));
        assertThat(applied.status()).isEqualTo(200);
        assertThat(get("/orders/" + order2, owner).at("/status").asText()).isEqualTo("PAID");
        assertThat(get("/mpesa/till-payments", owner).body()).isEmpty();
        assertThat(get("/activity?kind=MPESA_AUTO", owner).body().path("entries").size()).isEqualTo(1);
        assertThat(get("/activity?kind=MPESA_MATCHED", owner).body().path("entries").size()).isEqualTo(1);
        assertThat(get("/activity?kind=MPESA_MANUAL", owner).body().path("entries").size()).isZero();
        // Another workspace can't see it.
        String other = token(signup("retail"));
        assertThat(get("/mpesa/till-payments?status=ALL", other).body()).isEmpty();
    }

    @Test
    void moneyForAClosedPlanRequestIsNotAppliedAndIsFlaggedForTheTeam() throws Exception {
        JsonNode session = signup("retail");
        String owner = token(session);
        Res start = post("/billing/mpesa", owner, Map.of("plan", "GROWTH", "cycle", "MONTHLY", "phone", "0722000111"));
        assertThat(start.status()).isEqualTo(200);
        // The request is closed (replaced by a hand-recorded payment) before the money arrives.
        jdbc.update("UPDATE subscription_requests SET status = 'SUPERSEDED' WHERE id = ?::uuid", start.at("/subscriptionRequestId").asText());
        assertThat(waitFor(start.at("/id").asText(), owner).get("status").asText()).isEqualTo("UNAPPLIED");
        Map<String, Object> t = jdbc.queryForMap("SELECT status, plan FROM tenants WHERE id = ?::uuid", session.at("/tenant/id").asText());
        assertThat(t.get("status")).isNotEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT status FROM subscription_requests WHERE id = ?::uuid", String.class, start.at("/subscriptionRequestId").asText())).isEqualTo("SUPERSEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_notes WHERE tenant_id = ?::uuid AND note LIKE '%not already recorded by hand%'", Long.class, session.at("/tenant/id").asText())).isEqualTo(1);
    }

    /** Pays for Growth by prompt (the simulator confirms it) and returns the tenant id. */
    private String payPlan(JsonNode session, String cycle) throws Exception {
        String owner = token(session);
        Res start = post("/billing/mpesa", owner, Map.of("plan", "GROWTH", "cycle", cycle, "phone", "0722000111"));
        assertThat(start.status()).isEqualTo(200);
        assertThat(waitFor(start.at("/id").asText(), owner).get("status").asText()).isEqualTo("PAID");
        return session.at("/tenant/id").asText();
    }

    @Test
    void payingOnDayFiveOfTheFreeDaysKeepsTheFreeDays() throws Exception {
        JsonNode session = signup("retail");
        String id = session.at("/tenant/id").asText();
        // Day 5 of 21: 16 free days left.
        jdbc.update("UPDATE tenants SET trial_ends_at = date_trunc('second', now()) + interval '16 days' WHERE id = ?::uuid", id);
        payPlan(session, "MONTHLY");
        Map<String, Object> t = jdbc.queryForMap("""
                SELECT status, plan, paid_until = trial_ends_at + interval '1 month' AS a_month_after_free_days,
                       period_start = trial_ends_at AS starts_when_free_days_end FROM tenants WHERE id = ?::uuid""", id);
        assertThat(t.get("status")).isEqualTo("ACTIVE");
        assertThat(t.get("plan")).isEqualTo("GROWTH");
        assertThat(t.get("a_month_after_free_days")).isEqualTo(true);
        assertThat(t.get("starts_when_free_days_end")).isEqualTo(true);
        assertThat(jdbc.queryForObject("""
                SELECT r.period_from = t.trial_ends_at AND r.period_to = t.paid_until FROM subscription_requests r JOIN tenants t ON t.id = r.tenant_id
                WHERE r.tenant_id = ?::uuid AND r.status = 'PAID'""", Boolean.class, id)).isTrue();
    }

    @Test
    void payingForAYearInTheFreeDaysStartsTheYearWhenTheyEnd() throws Exception {
        JsonNode session = signup("retail");
        String id = session.at("/tenant/id").asText();
        jdbc.update("UPDATE tenants SET trial_ends_at = date_trunc('second', now()) + interval '10 days' WHERE id = ?::uuid", id);
        payPlan(session, "ANNUAL");
        assertThat(jdbc.queryForObject("SELECT paid_until = trial_ends_at + interval '12 months' FROM tenants WHERE id = ?::uuid", Boolean.class, id)).isTrue();
    }

    @Test
    void payingAfterTheFreeDaysEndedStartsToday() throws Exception {
        JsonNode session = signup("retail");
        String id = session.at("/tenant/id").asText();
        jdbc.update("UPDATE tenants SET trial_ends_at = now() - interval '2 days' WHERE id = ?::uuid", id);
        payPlan(session, "MONTHLY");
        assertThat(jdbc.queryForObject("SELECT abs(extract(epoch FROM paid_until - (now() + interval '1 month'))) < 120 FROM tenants WHERE id = ?::uuid",
                Boolean.class, id)).isTrue();
    }

    @Test
    void aRenewalStillAddsAMonthToTheBillDate() throws Exception {
        JsonNode session = signup("retail");
        String id = session.at("/tenant/id").asText();
        // Already paying, bill date in 5 days; the free days (long over) play no part.
        jdbc.update("""
                UPDATE tenants SET status = 'ACTIVE', plan = 'GROWTH', trial_ends_at = now() - interval '40 days',
                       paid_until = date_trunc('second', now()) + interval '5 days' WHERE id = ?::uuid""", id);
        java.sql.Timestamp before = jdbc.queryForObject("SELECT paid_until FROM tenants WHERE id = ?::uuid", java.sql.Timestamp.class, id);
        payPlan(session, "MONTHLY");
        assertThat(jdbc.queryForObject("SELECT paid_until = ?::timestamptz + interval '1 month' FROM tenants WHERE id = ?::uuid", Boolean.class, before, id)).isTrue();
    }
}
