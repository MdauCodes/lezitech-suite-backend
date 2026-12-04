package com.lezitech.suite.mpesa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Safaricom's payment check (STK Push Query) against a fake Daraja: what we send, and how each answer is read. */
class DarajaQueryTest {

    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger replyStatus = new AtomicInteger(200);
    private final AtomicReference<String> reply = new AtomicReference<>("{}");
    private PayAccount.Daraja account;

    @BeforeEach
    void fakeDaraja() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth/v1/generate", ex -> {
            byte[] b = "{\"access_token\":\"tok\",\"expires_in\":\"3599\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/mpesa/stkpushquery/v1/query", ex -> {
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = reply.get().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(replyStatus.get(), b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        account = new PayAccount.Daraja("http://127.0.0.1:" + server.getAddress().getPort(), "key", "secret", "pk", false, "174379", "174379", null);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private DarajaGateway.Query ask(int status, String body) {
        replyStatus.set(status);
        reply.set(body);
        return new DarajaGateway(json).query(account, "ws_CO_123");
    }

    @Test
    void sendsTheCheckoutIdWithTheSignedPassword() throws Exception {
        ask(200, "{\"ResponseCode\":\"0\",\"ResultCode\":\"0\",\"ResultDesc\":\"ok\"}");
        JsonNode sent = json.readTree(lastBody.get());
        assertThat(sent.path("BusinessShortCode").asText()).isEqualTo("174379");
        assertThat(sent.path("CheckoutRequestID").asText()).isEqualTo("ws_CO_123");
        String ts = sent.path("Timestamp").asText();
        assertThat(ts).matches("\\d{14}");
        assertThat(new String(Base64.getDecoder().decode(sent.path("Password").asText()), StandardCharsets.UTF_8)).isEqualTo("174379pk" + ts);
    }

    @Test
    void readsEachAnswer() {
        assertThat(ask(200, "{\"ResponseCode\":\"0\",\"ResultCode\":\"0\",\"ResultDesc\":\"processed\"}"))
                .isEqualTo(new DarajaGateway.Query("PAID", 0, "processed"));
        assertThat(ask(200, "{\"ResponseCode\":\"0\",\"ResultCode\":1032,\"ResultDesc\":\"Request cancelled by user\"}").state()).isEqualTo("CANCELLED");
        DarajaGateway.Query timeout = ask(200, "{\"ResponseCode\":\"0\",\"ResultCode\":\"1037\",\"ResultDesc\":\"DS timeout user cannot be reached\"}");
        assertThat(timeout.state()).isEqualTo("FAILED");
        assertThat(timeout.code()).isEqualTo(1037);
        assertThat(timeout.isFinal()).isTrue();
        // Still being processed: not final, try again later.
        DarajaGateway.Query busy = ask(500, "{\"requestId\":\"x\",\"errorCode\":\"500.001.1001\",\"errorMessage\":\"The transaction is being processed\"}");
        assertThat(busy.state()).isEqualTo("PENDING");
        assertThat(busy.isFinal()).isFalse();
        assertThat(ask(200, "{\"ResponseCode\":\"0\",\"ResultCode\":\"4999\",\"ResultDesc\":\"still under processing\"}").state()).isEqualTo("PENDING");
        // Anything else is not an answer: never read as paid or as failed.
        assertThat(ask(429, "{\"errorCode\":\"429.001.01\",\"errorMessage\":\"Too many requests\"}").state()).isEqualTo("UNKNOWN");
        assertThat(ask(200, "{\"ResponseCode\":\"0\"}").state()).isEqualTo("UNKNOWN");
        assertThat(ask(200, "not json").state()).isEqualTo("UNKNOWN");
        assertThat(ask(502, "").state()).isEqualTo("UNKNOWN");
    }

    @Test
    void safaricomUnreachableIsUnknownNotAnError() {
        server.stop(0);
        DarajaGateway.Query q = new DarajaGateway(json).query(account, "ws_CO_123");
        assertThat(q.state()).isEqualTo("UNKNOWN");
        assertThat(q.isFinal()).isFalse();
    }
}
