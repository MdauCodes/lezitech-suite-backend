package com.lezitech.suite.empties;

import com.lezitech.suite.common.Db;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Which products are cooking gas refills. Refills are zero-rated (0% VAT); a new cylinder sold with gas is 16%. */
public final class GasRefills {

    static final Pattern GAS_SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*kg");

    private GasRefills() {
    }

    /** The name rule: gas in the name or category, a size in kg, and "refill". */
    static boolean soundsLike(String name, String category) {
        String n = name.toLowerCase();
        return (n + " " + String.valueOf(category).toLowerCase()).contains("gas") && GAS_SIZE.matcher(n).find() && n.contains("refill");
    }

    /**
     * The active gas refills as {id, name, rate}: swapped cylinders, products not linked yet whose name says so, and
     * a product with sizes when every size is one (its sizes copy its rate whenever it is edited).
     */
    public static List<Map<String, Object>> list(Db db) {
        List<Map<String, Object>> all = db.list("""
                SELECT i.id, i.name, i.tax_rate AS rate, i.variant_of, i.variant_axes IS NOT NULL AS family,
                       i.container_id, i.container_mode AS mode, t.kind, c.name AS category
                FROM items i LEFT JOIN container_types t ON t.id = i.container_id LEFT JOIN categories c ON c.id = i.category_id
                WHERE i.active ORDER BY i.name""");
        List<Map<String, Object>> sizes = all.stream().filter(i -> !Boolean.TRUE.equals(i.get("family"))).filter(GasRefills::one).toList();
        return all.stream().filter(i -> {
            if (!Boolean.TRUE.equals(i.get("family"))) {
                return sizes.contains(i);
            }
            List<Map<String, Object>> own = all.stream().filter(v -> i.get("id").equals(v.get("variantOf"))).toList();
            return !own.isEmpty() && sizes.containsAll(own);
        }).toList();
    }

    /** Every product that is a gas refill, put away or not: their past sales still count. */
    static List<Object> everIds(Db db) {
        return db.list("""
                SELECT i.id, i.name, i.container_id, i.container_mode AS mode, t.kind, c.name AS category
                FROM items i LEFT JOIN container_types t ON t.id = i.container_id LEFT JOIN categories c ON c.id = i.category_id
                WHERE i.variant_axes IS NULL""").stream().filter(GasRefills::one).map(i -> i.get("id")).toList();
    }

    private static boolean one(Map<String, Object> i) {
        return i.get("containerId") != null
                ? "CYLINDER".equals(i.get("kind")) && "SWAP".equals(i.get("mode"))
                : soundsLike((String) i.get("name"), (String) i.get("category"));
    }
}
