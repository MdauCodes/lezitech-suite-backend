package com.lezitech.suite.sales;

import com.lezitech.suite.common.Db;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.tenant.TenantContext;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
public class ReceiptVerification {
    private final Db db;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public ReceiptVerification(Db db, JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.db = db;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
    }

    // Public by possession of a separate high-entropy receipt link. No customer data or management tokens.
    @GetMapping("/api/public/receipts/{slug}/{key}")
    public Map<String,Object> verify(@PathVariable String slug, @PathVariable UUID key,
            jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        var tenants = jdbc.queryForList("SELECT id FROM tenants WHERE slug=? AND status <> 'SUSPENDED'", UUID.class, slug);
        if (tenants.isEmpty()) throw ApiException.notFound("Receipt");
        return TenantContext.runAs(tenants.get(0), null, () -> tx.execute(s -> db.one("Receipt", """
                SELECT 'SALE' AS kind, t.name AS business, t.currency, o.number, o.total AS amount,
                       o.status, o.closed_at AS issued_at, NULL::text AS reference, NULL::text AS booking_status
                FROM orders o JOIN tenants t ON t.id=o.tenant_id
                WHERE o.tenant_id=:t AND o.receipt_key=:key AND o.status IN ('PAID','REFUNDED')
                UNION ALL
                SELECT 'DEPOSIT', t.name, 'KES', o.number, a.deposit_amount,
                       CASE WHEN o.status IN ('REFUNDED','VOID') THEN o.status ELSE a.deposit_status END,
                       r.updated_at, a.deposit_receipt, a.status
                FROM appointments a JOIN tenants t ON t.id=a.tenant_id
                JOIN mpesa_requests r ON r.tenant_id=a.tenant_id AND r.appointment_id=a.id
                  AND r.status='PAID' AND r.receipt=a.deposit_receipt AND r.purpose='APPOINTMENT'
                LEFT JOIN orders o ON o.id=a.order_id AND o.tenant_id=a.tenant_id
                WHERE a.tenant_id=:t AND a.receipt_key=:key AND a.deposit_status IN ('PAID','APPLIED')
                """, "key", key)));
    }
}
