package com.lezitech.suite.common;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prices and quantities as people type them in Excel: "KES 1,200/=", "Ksh. 85.00", "12 pcs", "120 per kg".
 * Anything that could mean two things ("2 for 50", "100-150", "5 cartons") is refused, never guessed.
 */
public final class SheetNumber {

    private static final String UNIT = "(?:pcs?|pieces?|units?|each|ea|nos?|items?|kgs?|kilos?|litres?|liters?|ltrs?|lts?|metres?|meters?|mtrs?)";
    private static final Pattern NOTHING = Pattern.compile("[-\\u2013\\u2014]+|n/?a|nil|none");
    private static final Pattern MONEY_BEFORE = Pattern.compile("^(?:kes|kshs?|shs?)(?![a-z])\\.?\\s*");
    private static final Pattern MONEY_AFTER = Pattern.compile("\\s*(?:/[-=]+|=+|(?<=\\d)/|(?<![a-z])(?:kes|kshs?|shs?|bob)\\.?|\\bonly)$");
    private static final Pattern PLAIN = Pattern.compile("-?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:e[+-]?\\d{1,2})?");
    private static final Pattern THOUSANDS = Pattern.compile("-?\\d{1,3}(?:(?:,\\d{3})+|(?: \\d{3})+)(?:\\.\\d+)?");
    private static final Pattern LAKHS = Pattern.compile("-?\\d{1,2}(?:,\\d{2})+,\\d{3}(?:\\.\\d+)?");
    private static final Pattern COMMA_CENTS = Pattern.compile("(-?\\d{1,3}(?:\\.\\d{3})+|-?\\d+),(\\d{1,2})");
    private static final Pattern K = Pattern.compile("(\\d+(?:\\.\\d+)?)k");

    /** Units that can't stand for one another: "50 kg" is not 50 bags, and "12 pcs" is not 12 cartons. */
    private static final Pattern SAID = Pattern.compile("(?<=[\\d=/. -])(?:per |/ ?|@ ?)?(?<![a-z])(" + UNIT + ")\\.?$");

    private SheetNumber() {
    }

    /** The weight or length a cell names ("120 per kg" is kg), in Busynez words; null when it names none, or only pieces. */
    public static String measureIn(Object cell) {
        Matcher said = SAID.matcher(clean(cell));
        String f = said.find() ? family(said.group(1)) : "any";
        return List.of("kg", "litre", "metre").contains(f) ? f : null;
    }

    /** False when the cell counts in another unit than the one it is sold by: "50 kg" of something sold by the bag. */
    public static boolean fits(Object cell, String soldBy) {
        // "50kg bag" starts with a figure but is a unit all the same; "20" is not one.
        String row = soldBy(soldBy) != null ? soldBy(soldBy) : clean(soldBy).matches(".*[a-z].*") ? clean(soldBy) : null, s = clean(cell);
        Matcher said = SAID.matcher(s);
        if (row == null || !said.find() || s.matches(".*(?<![a-z])" + forms(row) + "\\.?$")) {
            return true;
        }
        String cellSays = family(said.group(1)), rowSays = family(row);
        return cellSays.equals("any") || cellSays.equals(rowSays) || cellSays.equals("piece") && (rowSays.equals("other") || rowSays.equals("any"));
    }

    private static String clean(Object cell) {
        return cell == null ? "" : cell.toString().replace('\u00a0', ' ').replace('\u202f', ' ').trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    /** "Per kg", "1 kg" and "Kg." are all kg. Null when the unit column holds no word. */
    private static String soldBy(String unit) {
        String u = clean(unit).replaceFirst("^(?:per |1 |a )", "").replaceFirst("\\.$", "");
        return u.matches("\\p{L}.*") ? u : null;
    }

    /** One of it or many: box, boxes. */
    private static String forms(String unit) {
        String one = unit.matches(".*(?:x|ch|sh|ss)es") ? unit.substring(0, unit.length() - 2) : unit.matches(".{2,}[^s]s") ? unit.substring(0, unit.length() - 1) : unit;
        return "(?:" + Pattern.quote(unit) + "|" + Pattern.quote(one) + "(?:e?s)?)";
    }

    private static String family(String unit) {
        return unit.matches("each|ea") ? "any" : unit.matches("kgs?|kilos?|kilograms?") ? "kg" : unit.matches("l|litres?|liters?|ltrs?|lts?") ? "litre"
                : unit.matches("m|metres?|meters?|mtrs?") ? "metre" : unit.matches("g|gms?|grams?|mls?|cms?|cartons?|ctns?|crates?|dozens?|doz|bales?|cases?|trays?|box(?:es)?|pairs?") ? "measure"
                : unit.matches("pcs?|pieces?|units?|nos?|items?") ? "piece" : "other";
    }

    /** The number in a cell; null for an empty cell or a dash. rowUnit: what the row is sold by, so "5 crates" reads when it is sold by the crate. */
    public static BigDecimal read(Object cell, String rowUnit) {
        if (cell == null) {
            return null;
        }
        String s = clean(cell);
        if (s.isEmpty() || NOTHING.matcher(s).matches()) {
            return null;
        }
        if (PLAIN.matcher(s).matches()) {
            return new BigDecimal(s);
        }
        s = MONEY_BEFORE.matcher(s).replaceFirst("");
        // A unit column holding a number ("20") is not a unit, and must never eat the end of a price.
        String row = soldBy(rowUnit), unit = row == null ? UNIT : "(?:" + UNIT + "|" + forms(row) + ")";
        // "1,200/= each": what it is sold by first, then the shillings.
        s = s.replaceFirst("(?<=[\\d=/. -])\\s*(?:per |/ ?|@ ?)?(?<![a-z])" + unit + "\\.?$", "").trim();
        s = MONEY_AFTER.matcher(s).replaceFirst("").trim();
        Matcher k = K.matcher(s);
        Matcher cents = COMMA_CENTS.matcher(s);
        if (PLAIN.matcher(s).matches()) {
            return new BigDecimal(s);
        } else if (THOUSANDS.matcher(s).matches() || LAKHS.matcher(s).matches()) {
            return new BigDecimal(s.replace(",", "").replace(" ", ""));
        } else if (cents.matches()) {
            return new BigDecimal(cents.group(1).replace(".", "") + "." + cents.group(2));
        } else if (k.matches()) {
            return new BigDecimal(k.group(1)).movePointRight(3);
        }
        throw new IllegalArgumentException("not a number: " + cell);
    }
}
