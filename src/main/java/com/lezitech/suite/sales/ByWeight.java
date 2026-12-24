package com.lezitech.suite.sales;

import com.lezitech.suite.common.ApiException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * Items sold by measure: by the kg (meat) or by the litre (loose oil). The item carries {@code sold_by_weight} and its
 * unit says which; a line remembers it in {@code unit_name} ("kg" or "L", empty for counted items). The line quantity
 * has up to 3 decimals and the line total is whole shillings. This is the one place that decides which unit applies.
 */
public final class ByWeight {

    private static final BigDecimal MAX = BigDecimal.valueOf(1000);

    /**
     * "How much was sold, in which unit, for how much", from order_lines aliased {@code l}: the columns every such
     * question uses. Group by the unit ({@code l.unit_name}) as well: kilos, litres and pieces are never added together.
     */
    public static final String SOLD_COLUMNS = "l.unit_name AS unit, sum(l.qty) AS qty, sum(l.line_total) AS amount";

    private ByWeight() {
    }

    public static boolean is(Map<String, Object> item) {
        return Boolean.TRUE.equals(item.get("soldByWeight"));
    }

    /** The unit a measured item is sold in, from what its unit field says: "L" for litres, otherwise "kg". */
    public static String unitFor(Object unit) {
        return unit != null && unit.toString().trim().matches("(?i)l|litres?|liters?|ltrs?") ? "L" : "kg";
    }

    /** "kg" or "L" for an item sold by measure (needs soldByWeight and unit), null for a counted one. */
    public static String unitOf(Map<String, Object> item) {
        return is(item) ? unitFor(item.get("unit")) : null;
    }

    /** True for a bill line that was sold by measure. */
    public static boolean isLine(Map<String, Object> line) {
        return line.get("unitName") != null;
    }

    /** Decimals a line total is rounded to: whole shillings for measured lines. */
    public static int places(Map<String, Object> line) {
        return isLine(line) ? 0 : 2;
    }

    public static BigDecimal checkedQty(BigDecimal qty, String name, String unit) {
        if (qty.stripTrailingZeros().scale() > 3) {
            throw ApiException.bad(("L".equals(unit) ? "Measure " : "Weigh ") + name + " to 3 decimals at most, for example 0.750 " + unit);
        }
        if (qty.compareTo(MAX) > 0) {
            throw ApiException.bad("That is too much " + name + " for one line");
        }
        return qty;
    }

    /** How much the customer's amount buys, to 3 decimals. The amount is whole shillings and is exactly what is billed. */
    static BigDecimal quantityFor(BigDecimal amount, BigDecimal unitPrice, String name, String unit) {
        if (amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 0) {
            throw ApiException.bad("Type the amount for " + name + " in whole shillings, for example 50");
        }
        if (unitPrice.signum() <= 0) {
            throw ApiException.bad(name + " has no price yet, so it cannot be sold by amount");
        }
        BigDecimal qty = amount.divide(unitPrice, 3, RoundingMode.HALF_UP);
        if (qty.signum() == 0) {
            throw ApiException.bad("That amount is too little to measure any " + name);
        }
        return checkedQty(qty, name, unit);
    }

    /**
     * A saved line's total after its quantity or discount changes. A line sold by amount keeps the shillings the customer
     * paid while its quantity stays the same; a new quantity is priced again from the unit price.
     */
    public static BigDecimal lineTotal(Map<String, Object> line, BigDecimal qty, BigDecimal discount) {
        BigDecimal price = (BigDecimal) line.get("unitPrice");
        if (isLine(line) && qty.compareTo((BigDecimal) line.get("qty")) == 0) {
            BigDecimal oldDiscount = (BigDecimal) line.get("discount");
            BigDecimal oldTotal = (BigDecimal) line.get("lineTotal");
            if (price.multiply(qty).subtract(oldDiscount).setScale(0, RoundingMode.HALF_UP).compareTo(oldTotal) != 0) {
                // The amount was whole shillings; recover it even when the old discount had cents and the total was rounded.
                BigDecimal amount = oldTotal.add(oldDiscount).subtract(new BigDecimal("0.5")).setScale(0, RoundingMode.CEILING);
                return amount.subtract(discount).setScale(0, RoundingMode.HALF_UP);
            }
        }
        return price.multiply(qty).subtract(discount).setScale(places(line), RoundingMode.HALF_UP);
    }
}
