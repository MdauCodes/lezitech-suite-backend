package com.lezitech.suite.empties;

import com.lezitech.suite.activity.ActivityLog;
import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Body;
import com.lezitech.suite.common.Db;
import com.lezitech.suite.tenant.TenantContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** VAT on cooking gas refills: what a VAT-registered shop still charges it on, and the one tap that sets 0%. */
@RestController
@RequestMapping("/api/gas-vat")
@Transactional
public class GasVatController {

    private final Db db;
    private final ActivityLog activity;

    public GasVatController(Db db, ActivityLog activity) {
        this.db = db;
        this.activity = activity;
    }

    private boolean vatShop() {
        // tenants has no row-level security: always filter by this workspace.
        return "VAT".equals(db.value("SELECT settings->'tax'->>'regime' FROM tenants WHERE id = :t", String.class));
    }

    private static List<Map<String, Object>> charged(List<Map<String, Object>> refills) {
        return refills.stream().filter(i -> ((BigDecimal) i.get("rate")).signum() > 0).toList();
    }

    @GetMapping
    public Map<String, Object> view() {
        List<Map<String, Object>> refills = GasRefills.list(db);
        boolean vat = vatShop();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vat", vat);
        out.put("sellsGas", !refills.isEmpty());
        out.put("items", vat ? charged(refills).stream().map(i -> Map.of("id", i.get("id"), "name", i.get("name"), "rate", i.get("rate"))).toList() : List.of());
        out.put("refillIds", refills.stream().map(i -> i.get("id")).toList());
        return out;
    }

    /**
     * Month by month, what paid sales of gas refills came to and the VAT counted inside them, from the rate kept on each
     * line. Refunded and cancelled sales are left out, as on the Tax page. Stays after the products are set to 0%.
     */
    @GetMapping("/past")
    public Map<String, Object> past() {
        TenantContext.requireRole("MANAGER");
        List<Object> ids = vatShop() ? GasRefills.everIds(db) : List.of();
        List<Map<String, Object>> months = ids.isEmpty() ? List.of() : db.list("""
                SELECT to_char(o.closed_at AT TIME ZONE 'Africa/Nairobi', 'YYYY-MM') AS month, sum(l.line_total) AS sales,
                       sum(round(l.line_total * l.tax_rate / (100 + l.tax_rate), 2)) AS vat
                FROM order_lines l JOIN orders o ON o.id = l.order_id
                WHERE o.status IN ('PAID', 'CREDIT') AND o.kind <> 'QUOTE' AND o.channel <> 'DEPOSIT' AND o.closed_at IS NOT NULL
                  AND l.tax_rate > 0 AND l.item_id::text = ANY(string_to_array(:ids, ','))
                GROUP BY 1 ORDER BY 1 DESC""", "ids", ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
        return Map.of("months", months);
    }

    /** {ids}: exactly those shown, and only the ones that still qualify. Past sales keep the rate on their own lines. */
    @PostMapping("/zero")
    public Map<String, Object> zero(@RequestBody Map<String, Object> raw) {
        TenantContext.requireRole("MANAGER");
        if (!vatShop()) {
            throw ApiException.conflict("This is only for a business registered for VAT.");
        }
        Body b = new Body(raw);
        List<?> ids = b.raw("ids") instanceof List<?> l ? l : List.of();
        List<String> asked = ids.stream().map(String::valueOf).toList();
        int changed = 0;
        for (Map<String, Object> i : charged(GasRefills.list(db))) {
            UUID id = Empties.uuid(i.get("id"));
            if (!asked.contains(id.toString())) {
                continue;
            }
            BigDecimal old = (BigDecimal) i.get("rate");
            db.exec("UPDATE items SET tax_rate = 0 WHERE id = :id", "id", id);
            activity.record("GAS_VAT_ZERO", ActivityLog.NOTICE, "VAT on " + i.get("name") + " changed from " + Empties.plain(old) + "% to 0% (cooking gas refill)",
                    null, id, null, null, Map.of("oldRate", old, "newRate", 0));
            changed++;
        }
        return Map.of("changed", changed);
    }
}
