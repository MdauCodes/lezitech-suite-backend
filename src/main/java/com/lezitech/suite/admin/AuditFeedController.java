package com.lezitech.suite.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lezitech.suite.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * One read-only audit feed from three places: what LeziTech staff did (platform_audit), what staff did inside businesses
 * (activity_log) and what happened on the public website. Nothing here writes or edits anything.
 *
 * The business log is fenced per business by row-level security. It is read only inside a transaction that first runs
 * SET LOCAL ROLE suite_oversight (read-only, created in V87), so the role ends with the transaction. No other code
 * uses that role.
 */
@RestController
@RequestMapping("/api/admin/audit")
public class AuditFeedController {

    private static final ZoneId NAIROBI = ZoneId.of("Africa/Nairobi");
    private static final Set<String> SOURCES = Set.of("CONTROL", "BUSINESS", "WEBSITE");
    private static final Set<String> SEVERITIES = Set.of("INFO", "NOTICE", "CONCERN");
    private static final String LIKE = " ESCAPE '\\'";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    public AuditFeedController(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(txm);
        this.tx.setReadOnly(true);
    }

    /** The filters, already checked and turned into what the queries need. */
    private record Filter(Set<String> sources, UUID tenantId, String whoLike, String kind, String severity, OffsetDateTime from,
                          OffsetDateTime to, String qLike, String q, Instant cursorAt, String cursorId) {
    }

    private record Row(Instant at, String id, Map<String, Object> item) {
    }

    /**
     * The sources this team member may see: everyone with "read" sees control-panel actions; activity inside businesses
     * only for those who may already open a business as support ("impersonate"); website visitors only for those who may
     * already see traffic ("traffic").
     */
    static Set<String> allowedSources() {
        String role = AdminContext.admin().role();
        Set<String> out = new java.util.LinkedHashSet<>();
        out.add("CONTROL");
        if (AdminContext.can(role, "impersonate")) {
            out.add("BUSINESS");
        }
        if (AdminContext.can(role, "traffic")) {
            out.add("WEBSITE");
        }
        return out;
    }

    @GetMapping("/kinds")
    public Map<String, Object> kinds() {
        AdminContext.require("read");
        Set<String> allowed = allowedSources();
        List<Map<String, String>> out = new ArrayList<>();
        AuditLabels.CONTROL.forEach((k, l) -> out.add(Map.of("source", "CONTROL", "kind", k, "label", l)));
        if (allowed.contains("BUSINESS")) {
            AuditLabels.BUSINESS.forEach((k, l) -> out.add(Map.of("source", "BUSINESS", "kind", k, "label", l)));
        }
        if (allowed.contains("WEBSITE")) {
            AuditLabels.WEBSITE.forEach((k, l) -> out.add(Map.of("source", "WEBSITE", "kind", k, "label", l)));
        }
        return Map.of("kinds", out, "sources", allowed);
    }

    @GetMapping("/feed")
    public Map<String, Object> feed(@RequestParam(required = false) String source, @RequestParam(required = false) UUID tenantId,
                                    @RequestParam(required = false) String who, @RequestParam(required = false) String kind,
                                    @RequestParam(required = false) String severity, @RequestParam(required = false) LocalDate from,
                                    @RequestParam(required = false) LocalDate to, @RequestParam(required = false) String q,
                                    @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer size) {
        AdminContext.require("read");
        int n = size == null ? 50 : Math.max(1, Math.min(200, size));
        Set<String> sources = new java.util.LinkedHashSet<>();
        if (source == null || source.isBlank()) {
            sources.addAll(SOURCES);
        } else {
            for (String s : source.split(",")) {
                String u = s.trim().toUpperCase(Locale.ROOT);
                if (!SOURCES.contains(u)) {
                    throw ApiException.bad("Unknown source");
                }
                sources.add(u);
            }
        }
        // A source this team member may not see is left out, never shown.
        sources.retainAll(allowedSources());
        if ((from != null && (from.getYear() < 2000 || from.getYear() > 2200)) || (to != null && (to.getYear() < 2000 || to.getYear() > 2200))) {
            throw ApiException.bad("Choose dates between the years 2000 and 2200");
        }
        String sev = severity == null || severity.isBlank() ? null : severity.trim().toUpperCase(Locale.ROOT);
        if (sev != null && !SEVERITIES.contains(sev)) {
            throw ApiException.bad("Unknown severity");
        }
        String k = kind == null || kind.isBlank() ? null : kind.trim();
        Instant cAt = null;
        String cId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] p = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", 2);
                long micros = Long.parseLong(p[0]);
                cAt = Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000L);
                cId = p[1];
            } catch (RuntimeException e) {
                throw ApiException.bad("That page marker is not valid");
            }
        }
        Filter f = new Filter(sources, tenantId, Oversight.like(who), k, sev,
                from == null ? null : from.atStartOfDay(NAIROBI).toOffsetDateTime(),
                to == null ? null : to.plusDays(1).atStartOfDay(NAIROBI).toOffsetDateTime(),
                Oversight.like(q), q == null ? null : q.trim().toLowerCase(Locale.ROOT), cAt, cId);

        int lim = n + 1;
        List<Row> rows = new ArrayList<>();
        boolean sevOnly = sev != null;
        boolean controlKind = k != null && AuditLabels.CONTROL.containsKey(k);
        boolean businessKind = k != null && AuditLabels.BUSINESS.containsKey(k);
        boolean websiteKind = k != null && AuditLabels.WEBSITE.containsKey(k);
        if (sources.contains("CONTROL") && !sevOnly && !businessKind && !websiteKind) {
            rows.addAll(control(f, lim));
        }
        if (sources.contains("BUSINESS") && !controlKind && !websiteKind) {
            rows.addAll(business(f, lim));
        }
        if (sources.contains("WEBSITE") && !sevOnly && !controlKind && !businessKind) {
            rows.addAll(website(f, lim));
        }
        rows.sort(Comparator.comparing(Row::at).thenComparing(Row::id).reversed());
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < Math.min(n, rows.size()); i++) {
            items.add(rows.get(i).item());
        }
        String next = null;
        if (rows.size() > n) {
            Row last = rows.get(n - 1);
            long micros = last.at().getEpochSecond() * 1_000_000L + last.at().getNano() / 1000;
            next = Base64.getUrlEncoder().withoutPadding().encodeToString((micros + "|" + last.id()).getBytes(StandardCharsets.UTF_8));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("next", next);
        return out;
    }

    // ---------- the three sources ----------

    /** Builds a WHERE tail and its values side by side. */
    private static final class Where {
        final StringBuilder sql = new StringBuilder();
        final List<Object> args = new ArrayList<>();

        Where and(String clause, Object... values) {
            sql.append(" AND ").append(clause);
            args.addAll(List.of(values));
            return this;
        }
    }

    /** Time window and the "older than the last item" condition, which is the same shape for every source. */
    private static void when(Where w, Filter f, String atCol, String idExpr) {
        if (f.from() != null) {
            w.and(atCol + " >= cast(? as timestamptz)", f.from());
        }
        if (f.to() != null) {
            w.and(atCol + " < cast(? as timestamptz)", f.to());
        }
        if (f.cursorAt() != null) {
            OffsetDateTime c = OffsetDateTime.ofInstant(f.cursorAt(), ZoneOffset.UTC);
            w.and("(" + atCol + " < cast(? as timestamptz) OR (" + atCol + " = cast(? as timestamptz) AND " + idExpr + " < cast(? as text) COLLATE \"C\"))",
                    c, c, f.cursorId());
        }
    }

    private static List<String> codesMatching(Map<String, String> labels, String q) {
        List<String> out = new ArrayList<>();
        if (q != null && q.length() >= 2) {
            labels.forEach((code, label) -> {
                if (label.toLowerCase(Locale.ROOT).contains(q)) {
                    out.add(code);
                }
            });
        }
        return out;
    }

    /** A text search over some columns plus the kinds whose plain-words name matches. */
    private static void search(Where w, Filter f, Map<String, String> labels, String kindCol, String... textCols) {
        if (f.qLike() == null) {
            return;
        }
        List<String> parts = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        for (String c : textCols) {
            parts.add("lower(" + c + ") LIKE lower(cast(? as text))" + LIKE);
            vals.add(f.qLike());
        }
        List<String> codes = codesMatching(labels, f.q());
        if (!codes.isEmpty() && kindCol != null) {
            parts.add(kindCol + " IN (" + String.join(",", java.util.Collections.nCopies(codes.size(), "?")) + ")");
            vals.addAll(codes);
        }
        w.and("(" + String.join(" OR ", parts) + ")", vals.toArray());
    }

    private Map<String, Object> item(String id, String source, Instant at, String who, String kind, String label, String severity,
                                     Object bizId, Object bizName, String summary, Object detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("source", source);
        m.put("at", at.toString());
        m.put("who", who);
        m.put("kind", kind);
        m.put("label", label);
        m.put("severity", severity);
        m.put("business", bizId == null ? null : Map.of("id", bizId.toString(), "name", bizName == null ? "" : bizName.toString()));
        m.put("summary", summary);
        m.put("detail", detail);
        return m;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String text) {
        if (text == null) {
            return null;
        }
        try {
            return json.readValue(text, LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static Instant at(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        return rs.getObject(col, OffsetDateTime.class).toInstant();
    }

    private List<Row> control(Filter f, int lim) {
        String idExpr = "(('C-' || a.id::text) COLLATE \"C\")";
        Where w = new Where();
        if (f.tenantId() != null) {
            w.and("a.tenant_id = cast(? as uuid)", f.tenantId().toString());
        }
        if (f.whoLike() != null) {
            w.and("lower(a.admin_name) LIKE lower(cast(? as text))" + LIKE, f.whoLike());
        }
        if (f.kind() != null) {
            w.and("a.action = ?", f.kind());
        }
        when(w, f, "a.created_at", idExpr);
        search(w, f, AuditLabels.CONTROL, "a.action", "a.admin_name", "a.detail::text", "t.name");
        w.args.add(lim);
        return jdbc.query("""
                SELECT a.id::text AS rid, a.created_at, a.admin_name, a.action, a.tenant_id, t.name AS tenant_name, a.detail::text AS detail
                FROM platform_audit a LEFT JOIN tenants t ON t.id = a.tenant_id WHERE true""" + w.sql
                + " ORDER BY a.created_at DESC, " + idExpr + " DESC LIMIT ?", (rs, i) -> {
            String id = "C-" + rs.getString("rid");
            Instant at = at(rs, "created_at");
            String action = rs.getString("action");
            Map<String, Object> detail = parse(rs.getString("detail"));
            return new Row(at, id, item(id, "CONTROL", at, rs.getString("admin_name"), action, AuditLabels.control(action), null,
                    rs.getObject("tenant_id"), rs.getString("tenant_name"), AuditLabels.controlSummary(detail), detail));
        }, w.args.toArray());
    }

    private List<Row> business(Filter f, int lim) {
        String idExpr = "(('B-' || b.id::text) COLLATE \"C\")";
        Where w = new Where();
        if (f.tenantId() != null) {
            w.and("b.tenant_id = cast(? as uuid)", f.tenantId().toString());
        }
        if (f.whoLike() != null) {
            w.and("lower(b.user_name) LIKE lower(cast(? as text))" + LIKE, f.whoLike());
        }
        if (f.kind() != null) {
            w.and("b.kind = ?", f.kind());
        }
        if (f.severity() != null) {
            w.and("b.severity = ?", f.severity());
        }
        when(w, f, "b.created_at", idExpr);
        search(w, f, AuditLabels.BUSINESS, "b.kind", "b.summary", "b.detail::text", "t.name");
        w.args.add(lim);
        String sql = """
                SELECT b.id::text AS rid, b.created_at, b.user_name, b.approved_by, b.kind, b.severity, b.summary, b.amount, b.tenant_id,
                       t.name AS tenant_name, b.detail::text AS detail
                FROM activity_log b LEFT JOIN tenants t ON t.id = b.tenant_id WHERE true""" + w.sql
                + " ORDER BY b.created_at DESC, " + idExpr + " DESC LIMIT ?";
        // The only place that uses the oversight role; SET LOCAL ends it with this transaction.
        List<Row> out = tx.execute(status -> {
            jdbc.execute("SET LOCAL ROLE suite_oversight");
            return jdbc.query(sql, (rs, i) -> {
                String id = "B-" + rs.getString("rid");
                Instant at = at(rs, "created_at");
                String kind = rs.getString("kind");
                Map<String, Object> detail = parse(rs.getString("detail"));
                if (detail == null) {
                    detail = new LinkedHashMap<>();
                }
                if (rs.getBigDecimal("amount") != null) {
                    detail.put("amount", rs.getBigDecimal("amount"));
                }
                if (rs.getString("approved_by") != null) {
                    detail.put("approvedBy", rs.getString("approved_by"));
                }
                return new Row(at, id, item(id, "BUSINESS", at, rs.getString("user_name"), kind, AuditLabels.business(kind),
                        rs.getString("severity"), rs.getObject("tenant_id"), rs.getString("tenant_name"), rs.getString("summary"),
                        detail.isEmpty() ? null : detail));
            }, w.args.toArray());
        });
        return out == null ? List.of() : out;
    }

    private List<Row> website(Filter f, int lim) {
        List<Row> rows = new ArrayList<>();
        if (f.kind() == null || "VISIT".equals(f.kind())) {
            rows.addAll(visits(f, lim));
        }
        if (f.kind() == null || "SETUP_REQUEST".equals(f.kind())) {
            rows.addAll(setups(f, lim));
        }
        if (f.kind() == null || "CONTACT".equals(f.kind())) {
            rows.addAll(contacts(f, lim));
        }
        if (f.kind() == null || "SIGNUP".equals(f.kind())) {
            rows.addAll(signups(f, lim));
        }
        return rows;
    }

    private List<Row> visits(Filter f, int lim) {
        if (f.tenantId() != null || f.whoLike() != null) {
            return List.of();
        }
        String idExpr = "(('W-visit-' || v.id::text) COLLATE \"C\")";
        Where w = new Where();
        when(w, f, "v.created_at", idExpr);
        search(w, f, Map.of("VISIT", "Website visit"), "'VISIT'", "v.path", "v.referrer_host", "v.utm_source", "v.utm_campaign", "v.source", "v.source_detail", "v.site");
        w.args.add(lim);
        return jdbc.query("""
                SELECT v.id, v.created_at, v.site, v.path, v.referrer_host, v.utm_source, v.utm_medium, v.utm_campaign, v.has_gclid,
                       v.has_fbclid, v.device, v.first_visit, v.source, v.source_detail
                FROM visits v WHERE true""" + w.sql + " ORDER BY v.created_at DESC, " + idExpr + " DESC LIMIT ?", (rs, i) -> {
            String id = "W-visit-" + rs.getLong("id");
            Instant at = at(rs, "created_at");
            String path = rs.getString("path");
            String device = AuditLabels.deviceWords(rs.getString("device"));
            String source = rs.getString("source");
            String site = rs.getString("site");
            String summary = "Opened " + (path == null || path.isBlank() ? "the home page" : path)
                    + ("direct".equals(source) ? "" : " from " + AuditLabels.sourceWords(source, rs.getString("source_detail")))
                    + (device == null ? "" : ", " + device)
                    + ("app".equals(site) ? " (in the app)" : "business-page".equals(site) ? " (on a business page)" : "")
                    + (rs.getBoolean("first_visit") ? ", first visit" : "");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("site", site);
            d.put("path", path);
            d.put("referrer", rs.getString("referrer_host"));
            d.put("source", source);
            d.put("campaign", rs.getString("utm_campaign"));
            d.put("device", rs.getString("device"));
            d.put("firstVisit", rs.getBoolean("first_visit"));
            return new Row(at, id, item(id, "WEBSITE", at, null, "VISIT", AuditLabels.WEBSITE.get("VISIT"), null, null, null, summary, d));
        }, w.args.toArray());
    }

    private List<Row> setups(Filter f, int lim) {
        String idExpr = "(('W-setup-' || s.id::text) COLLATE \"C\")";
        Where w = new Where();
        if (f.tenantId() != null) {
            w.and("s.tenant_id = cast(? as uuid)", f.tenantId().toString());
        }
        if (f.whoLike() != null) {
            w.and("lower(s.contact_name) LIKE lower(cast(? as text))" + LIKE, f.whoLike());
        }
        when(w, f, "s.created_at", idExpr);
        search(w, f, Map.of("SETUP_REQUEST", "Asked to be set up"), "'SETUP_REQUEST'", "s.business_name", "s.contact_name", "s.town", "s.sector", "s.notes", "s.source");
        w.args.add(lim);
        return jdbc.query("""
                SELECT s.id::text AS rid, s.created_at, s.business_name, s.contact_name, s.sector, s.town, s.source, s.status, s.tenant_id, t.name AS tenant_name
                FROM setup_requests s LEFT JOIN tenants t ON t.id = s.tenant_id WHERE true""" + w.sql
                + " ORDER BY s.created_at DESC, " + idExpr + " DESC LIMIT ?", (rs, i) -> {
            String id = "W-setup-" + rs.getString("rid");
            Instant at = at(rs, "created_at");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("businessName", rs.getString("business_name"));
            d.put("sector", rs.getString("sector"));
            d.put("town", rs.getString("town"));
            d.put("cameFrom", rs.getString("source"));
            d.put("status", rs.getString("status"));
            return new Row(at, id, item(id, "WEBSITE", at, rs.getString("contact_name"), "SETUP_REQUEST", AuditLabels.WEBSITE.get("SETUP_REQUEST"),
                    null, rs.getObject("tenant_id"), rs.getString("tenant_name"), "Asked to be set up: " + rs.getString("business_name"), d));
        }, w.args.toArray());
    }

    private List<Row> contacts(Filter f, int lim) {
        String idExpr = "(('W-contact-' || m.id::text) COLLATE \"C\")";
        Where w = new Where();
        if (f.tenantId() != null) {
            w.and("m.tenant_id = cast(? as uuid)", f.tenantId().toString());
        }
        if (f.whoLike() != null) {
            w.and("lower(m.contact_name) LIKE lower(cast(? as text))" + LIKE, f.whoLike());
        }
        when(w, f, "m.created_at", idExpr);
        search(w, f, Map.of("CONTACT", "Sent a message"), "'CONTACT'", "m.message", "m.business_name", "m.contact_name", "m.page", "m.kind");
        w.args.add(lim);
        return jdbc.query("""
                SELECT m.id::text AS rid, m.created_at, m.kind, m.message, m.page, m.business_name, m.contact_name, m.tenant_id, t.name AS tenant_name
                FROM team_messages m LEFT JOIN tenants t ON t.id = m.tenant_id WHERE true""" + w.sql
                + " ORDER BY m.created_at DESC, " + idExpr + " DESC LIMIT ?", (rs, i) -> {
            String id = "W-contact-" + rs.getString("rid");
            Instant at = at(rs, "created_at");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("about", AuditLabels.humanise(rs.getString("kind")).toLowerCase(Locale.ROOT));
            d.put("message", rs.getString("message"));
            d.put("page", rs.getString("page"));
            d.put("businessName", rs.getString("business_name"));
            return new Row(at, id, item(id, "WEBSITE", at, rs.getString("contact_name"), "CONTACT", AuditLabels.WEBSITE.get("CONTACT"), null,
                    rs.getObject("tenant_id"), rs.getString("tenant_name"), "Sent a message", d));
        }, w.args.toArray());
    }

    private List<Row> signups(Filter f, int lim) {
        if (f.whoLike() != null) {
            return List.of();
        }
        String idExpr = "(('W-signup-' || t.id::text) COLLATE \"C\")";
        Where w = new Where();
        if (f.tenantId() != null) {
            w.and("t.id = cast(? as uuid)", f.tenantId().toString());
        }
        when(w, f, "t.created_at", idExpr);
        search(w, f, Map.of("SIGNUP", "New business signed up"), "'SIGNUP'", "t.name", "t.signup_source::text");
        w.args.add(lim);
        return jdbc.query("""
                SELECT t.id::text AS rid, t.created_at, t.name, t.sector, t.signup_source->>'source' AS src, t.signup_source->>'detail' AS src_detail,
                       t.signup_source->>'campaign' AS campaign
                FROM tenants t WHERE NOT t.is_demo""" + w.sql + " ORDER BY t.created_at DESC, " + idExpr + " DESC LIMIT ?", (rs, i) -> {
            String id = "W-signup-" + rs.getString("rid");
            Instant at = at(rs, "created_at");
            String src = rs.getString("src");
            String from = src == null ? "not known" : AuditLabels.sourceWords(src, rs.getString("src_detail"));
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("businessName", rs.getString("name"));
            d.put("sector", rs.getString("sector"));
            d.put("cameFrom", src);
            d.put("campaign", rs.getString("campaign"));
            return new Row(at, id, item(id, "WEBSITE", at, null, "SIGNUP", AuditLabels.WEBSITE.get("SIGNUP"), null, rs.getString("rid"),
                    rs.getString("name"), "Signed up: " + rs.getString("name") + (src == null ? ", where they came from isn't known" : ", came from " + from), d));
        }, w.args.toArray());
    }
}
