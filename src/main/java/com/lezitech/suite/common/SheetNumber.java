package com.lezitech.suite.common;

import java.math.BigDecimal;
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
    private static final Pattern MONEY_BEFORE = Pattern.compile("^(?:kes|kshs?|shs?)\\b\\.?\\s*");
    private static final Pattern MONEY_AFTER = Pattern.compile("\\s*(?:/[-=]+|=+|(?<=\\d)/|(?<![a-z])(?:kes|kshs?|shs?|bob)\\.?|\\bonly)$");
    private static final Pattern PLAIN = Pattern.compile("-?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:e[+-]?\\d{1,2})?");
    private static final Pattern THOUSANDS = Pattern.compile("-?\\d{1,3}(?:(?:,\\d{3})+|(?: \\d{3})+)(?:\\.\\d+)?");
    private static final Pattern LAKHS = Pattern.compile("-?\\d{1,2}(?:,\\d{2})+,\\d{3}(?:\\.\\d+)?");
    private static final Pattern COMMA_CENTS = Pattern.compile("(-?\\d{1,3}(?:\\.\\d{3})+|-?\\d+),(\\d{1,2})");
    private static final Pattern K = Pattern.compile("(\\d+(?:\\.\\d+)?)k");

    private SheetNumber() {
    }

    /** The number in a cell; null for an empty cell or a dash. rowUnit: what the row is sold by, so "5 crates" reads when it is sold by the crate. */
    public static BigDecimal read(Object cell, String rowUnit) {
        if (cell == null) {
            return null;
        }
        String s = cell.toString().replace('\u00a0', ' ').replace('\u202f', ' ').trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (s.isEmpty() || NOTHING.matcher(s).matches()) {
            return null;
        }
        s = MONEY_BEFORE.matcher(s).replaceFirst("");
        String unit = rowUnit == null || rowUnit.isBlank() ? UNIT : "(?:" + UNIT + "|" + Pattern.quote(rowUnit.trim().toLowerCase(Locale.ROOT)) + "s?)";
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
