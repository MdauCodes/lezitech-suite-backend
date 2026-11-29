package com.lezitech.suite.supply;

import com.lezitech.suite.common.ApiException;
import com.lezitech.suite.common.Db;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "What doesn't add up": for each item the chain loaded, accepted, delivered, sent back, weighed back, and where a step is
 * lower than the one before it. Plus the cash gaps and, per person, how many gaps and what they came to. These are questions
 * to ask, not proof. Buying and sorting steps come in a later phase and slot in before LOADED.
 */
@Service
@Transactional(readOnly = true)
public class GapsService {

    private final Db db;

    public GapsService(Db db) {
        this.db = db;
    }

    private static BigDecimal dec(Object o) {
        return o == null ? BigDecimal.ZERO : (BigDecimal) o;
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static Map<String, Object> step(String step, BigDecimal qty, Set<String> who) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("step", step);
        m.put("qty", qty.doubleValue());
        m.put("who", String.join(", ", who));
        return m;
    }

    private static Map<String, Object> person(Map<String, Map<String, Object>> people, Object id, Object name) {
        return people.computeIfAbsent(String.valueOf(id), k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("userId", id);
            m.put("name", name);
            m.put("gapsCount", 0);
            m.put("gapsValue", BigDecimal.ZERO);
            m.put("settledValue", BigDecimal.ZERO);
            m.put("letGoValue", BigDecimal.ZERO);
            return m;
        });
    }

    public Map<String, Object> gaps(String fromText, String toText) {
        LocalDate today = LocalDate.now(RoundsService.NAIROBI);
        LocalDate from = parse(fromText, null);
        LocalDate to = parse(toText, null);
        if (from == null && to == null) {
            from = today;
            to = today;
        } else if (from == null) {
            from = to;
        } else if (to == null) {
            to = from.isAfter(today) ? from : today;
        }
        if (to.isBefore(from) || from.isBefore(to.minusDays(92))) {
            throw ApiException.bad("Choose up to three months, with the start before the end");
        }
        List<Map<String, Object>> runs = db.list("""
                SELECT * FROM delivery_runs WHERE run_date BETWEEN :f AND :t AND status IN ('BACK', 'CLOSED') AND accepted_at IS NOT NULL
                ORDER BY run_date, created_at""", "f", from, "t", to);
        Map<String, Map<String, Object>> items = new LinkedHashMap<>();
        Map<String, BigDecimal[]> sums = new LinkedHashMap<>();
        Map<String, Map<String, Set<String>>> whos = new LinkedHashMap<>();
        List<Map<String, Object>> cash = new ArrayList<>();
        Map<String, Map<String, Object>> people = new LinkedHashMap<>();
        for (Map<String, Object> run : runs) {
            String runId = run.get("id").toString();
            boolean weighs = Boolean.TRUE.equals(run.get("weighReturns"));
            for (Map<String, Object> c : db.list("""
                    SELECT rl.item_id, rl.name, coalesce(rl.qty_loaded, rl.qty_planned) AS loaded, rl.qty_returned, i.unit,
                           coalesce((SELECT sum(sl.qty_received) FROM delivery_stop_lines sl JOIN delivery_stops s ON s.id = sl.stop_id
                                     WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND s.status IN ('CONFIRMED', 'PART')), 0) AS delivered,
                           coalesce((SELECT sum(sl.qty_sent_back) FROM delivery_stop_lines sl JOIN delivery_stops s ON s.id = sl.stop_id
                                     WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND s.status IN ('CONFIRMED', 'PART')), 0) AS sent_back,
                           coalesce(nullif((SELECT sum(sl.qty_sent * coalesce(ol.unit_price, 0)) / nullif(sum(sl.qty_sent), 0)
                                     FROM delivery_stop_lines sl JOIN delivery_stops s ON s.id = sl.stop_id
                                     LEFT JOIN order_lines ol ON ol.id = sl.order_line_id
                                     WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND s.status <> 'CANCELLED'), 0), nullif(i.price, 0), 0) AS price,
                           (SELECT string_agg(DISTINCT s.received_by_name, ', ') FROM delivery_stops s JOIN delivery_stop_lines sl ON sl.stop_id = s.id
                            WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND sl.qty_received > 0 AND s.received_by_name IS NOT NULL) AS clerks_got,
                           (SELECT string_agg(DISTINCT s.received_by_name, ', ') FROM delivery_stops s JOIN delivery_stop_lines sl ON sl.stop_id = s.id
                            WHERE s.run_id = rl.run_id AND sl.item_id = rl.item_id AND sl.qty_sent_back > 0 AND s.received_by_name IS NOT NULL) AS clerks_back
                    FROM delivery_run_lines rl LEFT JOIN items i ON i.id = rl.item_id WHERE rl.run_id = :r ORDER BY rl.name""", "r", run.get("id"))) {
                String key = c.get("itemId").toString();
                Map<String, Object> item = items.computeIfAbsent(key, k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("itemId", c.get("itemId"));
                    m.put("name", c.get("name"));
                    m.put("unit", c.get("unit"));
                    m.put("steps", new ArrayList<>());
                    m.put("gaps", new ArrayList<>());
                    return m;
                });
                BigDecimal[] t = sums.computeIfAbsent(key, k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
                BigDecimal loaded = dec(c.get("loaded"));
                BigDecimal delivered = dec(c.get("delivered"));
                BigDecimal back = dec(c.get("sentBack"));
                t[0] = t[0].add(loaded);
                t[1] = t[1].add(delivered);
                t[2] = t[2].add(back);
                Map<String, Set<String>> w = whos.computeIfAbsent(key, k -> {
                    Map<String, Set<String>> m = new LinkedHashMap<>();
                    for (String s : List.of("LOADED", "ACCEPTED", "DELIVERED", "SENT_BACK", "RETURNED")) {
                        m.put(s, new LinkedHashSet<>());
                    }
                    return m;
                });
                if (run.get("loadedByName") != null) {
                    w.get("LOADED").add(run.get("loadedByName").toString());
                }
                w.get("ACCEPTED").add(String.valueOf(run.get("driverName")));
                if (c.get("clerksGot") != null && delivered.signum() > 0) {
                    w.get("DELIVERED").add(c.get("clerksGot").toString());
                }
                if (c.get("clerksBack") != null && back.signum() > 0) {
                    w.get("SENT_BACK").add(c.get("clerksBack").toString());
                }
                if (weighs && run.get("returnedByName") != null) {
                    w.get("RETURNED").add(run.get("returnedByName").toString());
                    t[3] = t[3].add(dec(c.get("qtyReturned")));
                }
                BigDecimal price = dec(c.get("price"));
                BigDecimal missing = loaded.subtract(delivered).subtract(back);
                if (missing.signum() > 0) {
                    addGap(item, "ACCEPTED_TO_DELIVERED", missing, price, run.get("driverName"), runId);
                    count(people, run, missing.multiply(price));
                }
                if (weighs && run.get("returnedAt") != null) {
                    BigDecimal not = back.subtract(dec(c.get("qtyReturned")));
                    if (not.signum() > 0) {
                        addGap(item, "SENT_BACK_TO_RETURNED", not, price, run.get("driverName"), runId);
                        count(people, run, not.multiply(price));
                    }
                }
            }
            if (!Boolean.FALSE.equals(run.get("handinRequired"))) {
                BigDecimal expected = db.value("SELECT coalesce(sum(cash_collected), 0) FROM delivery_stops WHERE run_id = :r", BigDecimal.class, "r", run.get("id"));
                BigDecimal counted = run.get("countedCash") == null ? null : (BigDecimal) run.get("countedCash");
                BigDecimal settled = db.value("SELECT coalesce(sum(amount), 0) FROM delivery_settlements WHERE run_id = :r AND what = 'CASH'", BigDecimal.class, "r", run.get("id"));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("roundId", run.get("id"));
                m.put("driverName", run.get("driverName"));
                m.put("expected", expected.doubleValue());
                m.put("counted", counted == null ? null : counted.doubleValue());
                BigDecimal gap = counted == null ? null : expected.subtract(counted);
                m.put("gap", gap == null ? null : gap.doubleValue());
                m.put("settled", settled.doubleValue());
                cash.add(m);
                if (gap != null && gap.signum() > 0) {
                    count(people, run, gap);
                }
            }
            // What the owner did with the gaps of this round.
            for (Map<String, Object> s : db.list("SELECT how, amount FROM delivery_settlements WHERE run_id = :r", "r", run.get("id"))) {
                Map<String, Object> p = person(people, run.get("driverUserId"), run.get("driverName"));
                BigDecimal a = dec(s.get("amount"));
                if ("LET_GO".equals(s.get("how"))) {
                    p.put("letGoValue", ((BigDecimal) p.get("letGoValue")).add(a));
                } else {
                    p.put("settledValue", ((BigDecimal) p.get("settledValue")).add(a));
                }
            }
        }
        List<Map<String, Object>> itemOut = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : items.entrySet()) {
            Map<String, Object> item = e.getValue();
            BigDecimal[] t = sums.get(e.getKey());
            Map<String, Set<String>> w = whos.get(e.getKey());
            List<Map<String, Object>> steps = new ArrayList<>();
            steps.add(step("LOADED", t[0], w.get("LOADED")));
            steps.add(step("ACCEPTED", t[0], w.get("ACCEPTED")));
            steps.add(step("DELIVERED", t[1], w.get("DELIVERED")));
            steps.add(step("SENT_BACK", t[2], w.get("SENT_BACK")));
            if (!w.get("RETURNED").isEmpty()) {
                steps.add(step("RETURNED", t[3], w.get("RETURNED")));
            }
            item.put("steps", steps);
            itemOut.add(item);
        }
        List<Map<String, Object>> peopleOut = new ArrayList<>();
        for (Map<String, Object> p : people.values()) {
            Map<String, Object> m = new LinkedHashMap<>(p);
            m.put("gapsValue", money((BigDecimal) p.get("gapsValue")).doubleValue());
            m.put("settledValue", money((BigDecimal) p.get("settledValue")).doubleValue());
            m.put("letGoValue", money((BigDecimal) p.get("letGoValue")).doubleValue());
            peopleOut.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("items", itemOut);
        out.put("cash", cash);
        out.put("people", peopleOut);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void addGap(Map<String, Object> item, String between, BigDecimal qty, BigDecimal price, Object who, String roundId) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("between", between);
        g.put("qty", qty.doubleValue());
        g.put("value", money(qty.multiply(price)).doubleValue());
        g.put("who", who);
        g.put("roundId", roundId);
        ((List<Map<String, Object>>) item.get("gaps")).add(g);
    }

    private static void count(Map<String, Map<String, Object>> people, Map<String, Object> run, BigDecimal value) {
        Map<String, Object> p = person(people, run.get("driverUserId"), run.get("driverName"));
        p.put("gapsCount", ((Integer) p.get("gapsCount")) + 1);
        p.put("gapsValue", ((BigDecimal) p.get("gapsValue")).add(value));
    }

    private static LocalDate parse(String d, LocalDate fallback) {
        if (d == null || d.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(d);
        } catch (RuntimeException e) {
            throw ApiException.bad("Give the date as year-month-day, for example 2026-03-05");
        }
    }
}
