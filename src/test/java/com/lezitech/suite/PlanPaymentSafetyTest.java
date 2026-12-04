package com.lezitech.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.lezitech.suite.mpesa.DarajaGateway;
import com.lezitech.suite.mpesa.MpesaConfig;
import com.lezitech.suite.mpesa.MpesaService;
import com.lezitech.suite.mpesa.PayHeroGateway;
import com.lezitech.suite.mpesa.StkResult;
import com.lezitech.suite.settings.PlanActivation;
import com.lezitech.suite.support.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * Plan payments by M-Pesa when something goes wrong: the plan can't be switched on after the money came, the provider's
 * message never arrives, or a Daraja message says paid but Safaricom's own check disagrees. M-Pesa is "on" here with
 * LeziTech's own PayHero and Daraja accounts, and both providers are stand-ins, so no money moves.
 */
// Its own app (stand-in providers), closed after this class so its background jobs never pick up other tests' work.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {"suite.mpesa.recheck-first-ms=3600000", "suite.mpesa.recheck-every-ms=3600000"})
class PlanPaymentSafetyTest extends IntegrationTest {

    @TestConfiguration
    static class LiveLikeMpesa {
        @Bean
        @Primary
        MpesaConfig liveLikeMpesa() {
            return new MpesaConfig("on", "https://daraja.invalid", "key", "secret", "174379", "passkey", "https://api.invalid",
                    "", "test-c2b-secret", 4000, "https://payhero.invalid", "user", "pass", 42);
        }
    }

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MpesaService mpesa;
    @MockBean
    PayHeroGateway payHero;
    @MockBean
    DarajaGateway daraja;
    @SpyBean
    PlanActivation plans;

    @BeforeEach
    void promptsAreAccepted() {
        when(payHero.stkPush(any(), anyString(), any(), anyString(), any()))
                .thenAnswer(inv -> new StkResult(null, null, "PH-" + UUID.randomUUID()));
    }

    /** One plan prompt, as the owner pressing Pay now would send it. */
    record Prompt(String tenant, String owner, UUID mpesaId, UUID subId, String token, String ref) {
    }

    private Prompt payNow(String cycle) {
        JsonNode session = signup("retail");
        String owner = token(session);
        Res start = post("/billing/mpesa", owner, Map.of("plan", "GROWTH", "cycle", cycle, "phone", "0722000111"));
        assertThat(start.status()).isEqualTo(200);
        UUID id = UUID.fromString(start.at("/id").asText());
        Map<String, Object> r = jdbc.queryForMap("SELECT callback_token, provider_ref FROM mpesa_requests WHERE id = ?", id);
        return new Prompt(session.at("/tenant/id").asText(), owner, id, UUID.fromString(start.at("/subscriptionRequestId").asText()),
                (String) r.get("callback_token"), (String) r.get("provider_ref"));
    }

    /** The same prompt as if it had gone through LeziTech's Daraja paybill instead of PayHero. */
    private Prompt viaDaraja(Prompt p) {
        String checkout = "ws_CO_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        jdbc.update("UPDATE mpesa_requests SET provider = 'DARAJA', provider_ref = NULL, checkout_request_id = ? WHERE id = ?", checkout, p.mpesaId());
        return new Prompt(p.tenant(), p.owner(), p.mpesaId(), p.subId(), p.token(), checkout);
    }

    private void ago(Prompt p, String interval) {
        jdbc.update("UPDATE mpesa_requests SET created_at = now() - ?::interval, updated_at = now() - ?::interval WHERE id = ?", interval, interval, p.mpesaId());
    }

    private Map<String, Object> request(Prompt p) {
        return jdbc.queryForMap("SELECT status, result_code, receipt, result_desc FROM mpesa_requests WHERE id = ?", p.mpesaId());
    }

    private String tenantStatus(Prompt p) {
        return jdbc.queryForObject("SELECT status FROM tenants WHERE id = ?::uuid", String.class, p.tenant());
    }

    private long flags(Prompt p, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM platform_audit WHERE tenant_id = ?::uuid AND action = ?", Long.class, p.tenant(), action);
    }

    private long notes(Prompt p) {
        return jdbc.queryForObject("SELECT count(*) FROM tenant_notes WHERE tenant_id = ?::uuid AND admin_name = 'System'", Long.class, p.tenant());
    }

    private Map<String, Object> darajaPaid(Prompt p, String receipt, int amount) {
        return Map.of("Body", Map.of("stkCallback", Map.of("CheckoutRequestID", p.ref(), "ResultCode", 0, "ResultDesc", "Processed",
                "CallbackMetadata", Map.of("Item", List.of(Map.of("Name", "Amount", "Value", amount), Map.of("Name", "MpesaReceiptNumber", "Value", receipt))))));
    }

    // ---------- A: money taken, plan not switched on ----------

    @Test
    void whenThePlanCannotBeSwitchedOnThePaymentEndsNotAppliedAndTheTeamIsTold() {
        Prompt p = payNow("MONTHLY");
        doThrow(new IllegalStateException("database hiccup")).when(plans).activate(eq(p.subId()), eq("MPESA"), any());
        when(payHero.status(any(), eq(p.ref()))).thenReturn(new PayHeroGateway.Status("PAID", "RCPTA1", new BigDecimal("4500"), "ok"));

        assertThat(post("/public/payhero/" + p.token(), null, Map.of()).status()).isEqualTo(200);

        Map<String, Object> r = request(p);
        assertThat(r.get("status")).isEqualTo("UNAPPLIED");
        assertThat(r.get("result_code")).isEqualTo(0);
        assertThat((String) r.get("result_desc")).contains("could not be switched on").contains("database hiccup");
        assertThat(tenantStatus(p)).isEqualTo("TRIAL");
        assertThat(flags(p, "billing.payment_not_applied")).isEqualTo(1);
        assertThat(notes(p)).isEqualTo(1);

        // PayHero repeats its message: nothing changes and nobody is told twice.
        post("/public/payhero/" + p.token(), null, Map.of());
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("UNAPPLIED");
        assertThat(flags(p, "billing.payment_not_applied")).isEqualTo(1);
    }

    @Test
    void aPaymentWhoseRecordingStoppedHalfWayIsFlaggedNotLeftWaiting() {
        Prompt p = payNow("MONTHLY");
        // The result was taken, then the server stopped before the plan was switched on.
        jdbc.update("UPDATE mpesa_requests SET result_code = 0, receipt = 'RCPTHALF', updated_at = now() - interval '11 minutes' WHERE id = ?", p.mpesaId());
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("UNAPPLIED");
        assertThat(flags(p, "billing.payment_not_applied")).isEqualTo(1);
        mpesa.recheckWaiting();
        assertThat(flags(p, "billing.payment_not_applied")).isEqualTo(1);
    }

    // ---------- B: the provider's message never came ----------

    @Test
    void aLostPayHeroMessageIsPickedUpByTheBackgroundCheck() {
        Prompt p = payNow("MONTHLY");
        when(payHero.status(any(), eq(p.ref()))).thenReturn(new PayHeroGateway.Status("PAID", "RCPTB1", new BigDecimal("4500"), "ok"));

        // Too fresh: the customer may still be typing the PIN.
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("PENDING");

        ago(p, "3 minutes");
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("PAID");
        assertThat(request(p).get("receipt")).isEqualTo("RCPTB1");
        assertThat(tenantStatus(p)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT status FROM subscription_requests WHERE id = ?", String.class, p.subId())).isEqualTo("PAID");

        // Two runs at once (or one after the other) record it once.
        mpesa.recheckWaiting();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM subscription_requests WHERE tenant_id = ?::uuid AND status = 'PAID'", Long.class, p.tenant())).isEqualTo(1);
    }

    @Test
    void aLostDarajaMessageIsConfirmedWithSafaricomsCheck() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        ago(p, "3 minutes");
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("PENDING", null, "The transaction is being processed"));
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("PENDING");
        assertThat(request(p).get("result_code")).isNull();

        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("UNKNOWN", null, "Couldn't ask Safaricom"));
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("PENDING");

        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("PAID", 0, "The service request is processed successfully."));
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("PAID");
        assertThat(tenantStatus(p)).isEqualTo("ACTIVE");
        // Safaricom's check gives no M-Pesa code: the payment says how it was confirmed and which prompt it was.
        Map<String, Object> sub = jdbc.queryForMap("SELECT paid_via, mpesa_receipt, activated_by, activated_reason FROM subscription_requests WHERE id = ?", p.subId());
        assertThat(sub.get("paid_via")).isEqualTo("MPESA");
        assertThat(sub.get("mpesa_receipt")).isNull();
        assertThat(sub.get("activated_by")).isEqualTo("Automatic (M-Pesa check)");
        assertThat((String) sub.get("activated_reason")).contains(p.ref());
    }

    @Test
    void aDarajaPromptTheCustomerTurnedDownIsClosedByTheCheck() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        ago(p, "3 minutes");
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("CANCELLED", 1032, "Request cancelled by user"));
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("CANCELLED");
        assertThat(tenantStatus(p)).isEqualTo("TRIAL");
    }

    @Test
    void aPromptWithNoAnswerAfter48HoursIsFlaggedToTheTeam() {
        Prompt p = payNow("MONTHLY");
        when(payHero.status(any(), eq(p.ref()))).thenReturn(new PayHeroGateway.Status("PENDING", null, null, ""));
        ago(p, "47 hours");
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("PENDING");
        assertThat(flags(p, "billing.payment_unanswered")).isZero();

        ago(p, "49 hours");
        mpesa.recheckWaiting();
        Map<String, Object> r = request(p);
        assertThat(r.get("status")).isEqualTo("FAILED");
        assertThat(r.get("result_code")).isEqualTo(-2);
        assertThat(flags(p, "billing.payment_unanswered")).isEqualTo(1);
        assertThat(notes(p)).isEqualTo(1);
        mpesa.recheckWaiting();
        assertThat(flags(p, "billing.payment_unanswered")).isEqualTo(1);
    }

    // ---------- D: a Daraja message saying paid is checked with Safaricom first ----------

    @Test
    void aDarajaMessageConfirmedBySafaricomSwitchesThePlanOn() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("PAID", 0, "ok"));
        assertThat(post("/public/mpesa/stk/" + p.token(), null, darajaPaid(p, "RCPTD1", 4500)).status()).isEqualTo(200);
        assertThat(request(p).get("status")).isEqualTo("PAID");
        assertThat(request(p).get("receipt")).isEqualTo("RCPTD1");
        assertThat(tenantStatus(p)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT mpesa_receipt FROM subscription_requests WHERE id = ?", String.class, p.subId())).isEqualTo("RCPTD1");
    }

    @Test
    void aDarajaMessageSafaricomDeniesIsNotAppliedAndIsFlagged() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("FAILED", 1037, "DS timeout user cannot be reached"));
        assertThat(post("/public/mpesa/stk/" + p.token(), null, darajaPaid(p, "FAKE1", 4500)).status()).isEqualTo(200);
        Map<String, Object> r = request(p);
        assertThat(r.get("status")).isEqualTo("FAILED");
        assertThat(r.get("result_code")).isEqualTo(1037);
        assertThat(tenantStatus(p)).isEqualTo("TRIAL");
        assertThat(jdbc.queryForObject("SELECT status FROM subscription_requests WHERE id = ?", String.class, p.subId())).isEqualTo("PENDING");
        assertThat(flags(p, "billing.payment_check_refused")).isEqualTo(1);
        assertThat(notes(p)).isEqualTo(1);
    }

    @Test
    void whenSafaricomCantBeAskedTheMessageWaitsForTheBackgroundCheck() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("UNKNOWN", null, "Couldn't ask Safaricom"));
        post("/public/mpesa/stk/" + p.token(), null, darajaPaid(p, "RCPTD3", 4500));
        Map<String, Object> r = request(p);
        assertThat(r.get("status")).isEqualTo("PENDING");
        assertThat(r.get("result_code")).isNull();
        assertThat(tenantStatus(p)).isEqualTo("TRIAL");

        // Safaricom answers later: the background check settles it, keeping the M-Pesa code from the message.
        ago(p, "3 minutes");
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("PAID", 0, "ok"));
        mpesa.recheckWaiting();
        assertThat(request(p).get("status")).isEqualTo("PAID");
        assertThat(tenantStatus(p)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT mpesa_receipt FROM subscription_requests WHERE id = ?", String.class, p.subId())).isEqualTo("RCPTD3");
    }

    @Test
    void aConfirmedDarajaPaymentForLessThanAskedIsStillNotApplied() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("PAID", 0, "ok"));
        post("/public/mpesa/stk/" + p.token(), null, darajaPaid(p, "RCPTD4", 10));
        assertThat(request(p).get("status")).isEqualTo("UNAPPLIED");
        assertThat(tenantStatus(p)).isEqualTo("TRIAL");
        assertThat(flags(p, "billing.payment_not_applied")).isEqualTo(1);
    }

    @Test
    void aCodeLeftByMpesaWhileTheCheckRanIsKeptAndRepeatsChangeNothing() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        ago(p, "3 minutes");
        // The message's code lands after the background check read the row (simulated by storing it first, as it would be).
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("PENDING", null, "being processed"));
        post("/public/mpesa/stk/" + p.token(), null, darajaPaid(p, "RCPTRACE", 4500));
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("PAID", 0, "ok"));
        mpesa.recheckWaiting();
        assertThat(request(p).get("receipt")).isEqualTo("RCPTRACE");
        assertThat(jdbc.queryForObject("SELECT mpesa_receipt FROM subscription_requests WHERE id = ?", String.class, p.subId())).isEqualTo("RCPTRACE");
        // Safaricom repeats its message and the check runs again: still one payment, plan period not extended twice.
        java.sql.Timestamp until = jdbc.queryForObject("SELECT paid_until FROM tenants WHERE id = ?::uuid", java.sql.Timestamp.class, p.tenant());
        post("/public/mpesa/stk/" + p.token(), null, darajaPaid(p, "RCPTRACE", 4500));
        mpesa.recheckWaiting();
        assertThat(jdbc.queryForObject("SELECT paid_until FROM tenants WHERE id = ?::uuid", java.sql.Timestamp.class, p.tenant())).isEqualTo(until);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM subscription_requests WHERE tenant_id = ?::uuid AND status = 'PAID'", Long.class, p.tenant())).isEqualTo(1);
    }

    @Test
    void after48HoursAPaymentMpesaCalledPaidIsFlaggedAsSuch() {
        Prompt p = viaDaraja(payNow("MONTHLY"));
        when(daraja.query(any(), eq(p.ref()))).thenReturn(new DarajaGateway.Query("UNKNOWN", null, "down"));
        post("/public/mpesa/stk/" + p.token(), null, darajaPaid(p, "RCPT48", 4500));
        ago(p, "49 hours");
        mpesa.recheckWaiting();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_notes WHERE tenant_id = ?::uuid AND note LIKE '%said this was PAID (code RCPT48)%'", Long.class, p.tenant())).isEqualTo(1);
    }
}
