package com.lezitech.suite.admin;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Plain-words names for every kind of audit entry, and short plain text for what each one carried. No raw codes reach the screen. */
public final class AuditLabels {

    private AuditLabels() {
    }

    public static final Map<String, String> CONTROL = new LinkedHashMap<>();
    public static final Map<String, String> BUSINESS = new LinkedHashMap<>();
    public static final Map<String, String> WEBSITE = new LinkedHashMap<>();

    private static void c(String code, String label) {
        CONTROL.put(code, label);
    }

    private static void b(String code, String label) {
        BUSINESS.put(code, label);
    }

    static {
        c("auth.signin", "Signed in");
        c("auth.signin_failed", "Sign-in failed");
        c("auth.code_failed", "Wrong or expired code");
        c("billing.approve", "Approved a payment");
        c("billing.reject", "Turned down a payment");
        c("billing.payment_not_applied", "Payment received but not applied");
        c("billing.payment_check_refused", "M-Pesa said paid, Safaricom's check said not");
        c("billing.payment_unanswered", "M-Pesa prompt never answered");
        c("demo.reset", "Reset a demo");
        c("offer.create", "Started an offer");
        c("offer.stop", "Stopped an offer");
        c("payments.remove", "Removed payment setup");
        c("payments.save", "Saved payment setup");
        c("payments.test", "Tested payment setup");
        c("platform.kind_plans", "Changed plans for a kind of business");
        c("platform.plan_offers", "Changed plan offers");
        c("platform.plan_tools", "Changed what each plan includes");
        c("platform.plans", "Changed plan prices");
        c("platform.price_notices", "Told businesses about a price change");
        c("platform.trial_days", "Changed the free trial length");
        c("sector.enable", "Turned on a type of business");
        c("sector.disable", "Turned off a type of business");
        c("sector.plan_names", "Renamed plans for a type of business");
        c("setup.update", "Updated a setup request");
        c("team.add", "Added a team member");
        c("team.invite_send", "Sent a team invite");
        c("team.invite_accept", "Accepted a team invite");
        c("team.reset_request", "Asked to reset a password");
        c("team.reset_complete", "Reset a password");
        c("team.update", "Changed a team member");
        c("trial.extend", "Gave more free days");
        c("trial.whatsapp_reminder", "Sent a trial reminder on WhatsApp");
        c("workspace.ask_help", "Asked a business for help access");
        c("workspace.create", "Created a business");
        c("workspace.free_days", "Gave free days");
        c("workspace.handover", "Handed a business over");
        c("workspace.impersonate", "Opened a business as support");
        c("workspace.modules", "Changed a business's tools");
        c("workspace.note", "Added a note to a business");
        c("workspace.notice_whatsapp", "Sent a notice on WhatsApp");
        c("workspace.offer_apply", "Gave a business an offer");
        c("workspace.offer_end", "Ended a business's offer");
        c("workspace.open_code", "Asked for a code to open a business");
        c("workspace.open_code_failed", "Wrong code to open a business");
        c("workspace.owner_email", "Changed the owner's email");
        c("workspace.owner_email_old_not_told", "Changed the owner's email without telling the old one");
        c("workspace.paid_while_paused", "Payment came in while the business was paused");
        c("workspace.plan_change", "Changed a business's plan");
        c("workspace.reactivate", "Switched a business back on");
        c("workspace.record_payment", "Recorded a payment");
        c("workspace.reminder", "Sent a payment reminder");
        c("workspace.signin_code", "Sent a sign-in code to an owner");
        c("workspace.suspend", "Paused a business");
        c("workspace.user_code", "Sent a code to a business user");
        c("workspace.welcome_code", "Sent a welcome code");

        b("PRICE_CHANGE", "Price changed at the till");
        b("BELOW_LOWEST_PRICE", "Sold below the lowest price");
        b("DISCOUNT", "Discount");
        b("CUSTOM_ITEM", "Item typed in by hand");
        b("VOID", "Bill cancelled");
        b("REFUND", "Refund");
        b("ITEM_PRICE_EDIT", "Item price edited");
        b("STOCK_COUNT", "Stock count difference");
        b("EMPTIES_SHORT", "Empties missing on a count");
        b("EMPTIES_LOST", "Customer lost a cylinder or bottle");
        b("EMPTIES_DEPOSIT_BACK", "Deposit given back");
        b("EMPTIES_OVER_LIMIT", "Deposit above the legal limit");
        b("EMPTIES_OTHER_BRAND", "Another brand's empty cylinder taken");
        b("EMPTIES_CORRECTED", "Containers with a customer corrected");
        b("EMPTIES_OTHER_PLACE", "Returned at another branch");
        b("EMPTIES_DEPOSIT_CHANGED", "Deposit differed on a sale made without internet");
        b("CASH_SHORT", "Cash short at close");
        b("CASH_OVER", "Cash over at close");
        b("TILL_CHECKED", "Till checked and locked");
        b("TILL_UNLOCKED", "Till unlocked");
        b("ACCESS_CHANGE", "Who can do what changed");
        b("STAFF_CHANGE", "Staff changed");
        b("AGE_CHECK", "Age checked");
        b("AGE_CHECK_NO", "Sale refused after age check");
        b("AGE_CHECK_SKIPPED", "Age check skipped");
        b("APPROVAL_ANSWERED", "Manager answered a request");
        b("APPROVAL_ASKED", "Asked a manager to approve");
        b("ATTENDANCE_FLAG", "Clock-in that looks wrong");
        b("BELOW_COST", "Sold below cost");
        b("BOTTLE_COUNT", "Bottle count difference");
        b("CARCASS", "Carcass received");
        b("MPESA_CHANGE", "Cash given back for extra M-Pesa");
        b("GIVE_BACK_DIFFERS", "Change differed on a sale made without internet");
        b("CATERING_BOOKED", "Catering order booked");
        b("CATERING_CANCELLED", "Catering order cancelled");
        b("CATERING_PAYMENT", "Catering payment taken");
        b("CATERING_PRICE", "Catering price changed");
        b("DELIVERY_ETIMS_CREDIT", "Delivery credit note issued");
        b("DELIVERY_MISSED", "Delivery missed");
        b("DELIVERY_NOT_BILLED_RIGHT", "Delivery not billed right");
        b("DELIVERY_OVERPAID", "Delivery overpaid");
        b("DELIVERY_SENT_BACK", "Delivery sent back");
        b("DELIVERY_SHORT", "Delivery came short");
        b("EMAIL_CHANGED", "Email changed");
        b("EXPENSE_CHANGE", "Expense changed");
        b("GAP_LET_GO", "Cash gap let go");
        b("GAP_PAID_NOW", "Cash gap paid now");
        b("GAP_TO_WAGE", "Cash gap taken from wage");
        b("ITEM_AGE_FLAG", "Item needs an age check");
        b("ITEM_REMOVED", "Item removed from a bill");
        b("KITCHEN_CHANGE", "Kitchen order changed");
        b("LOAD_ACCEPTED", "Load accepted");
        b("MARKET_CASH", "Market cash difference");
        b("PENALTY_LIFTED", "Late-payment penalty lifted");
        b("PLAN_CHANGE", "Plan changed");
        b("RETURN_SHORT", "Return came short");
        b("ROUND_CANCELLED", "Round cancelled");
        b("ROUND_CASH_UNAPPLIED", "Round cash not applied");
        b("ROUND_COUNTED", "Round counted");
        b("ROUND_RELEASED", "Round released");
        b("SHORT_DELIVERY", "Short delivery");
        b("SUPPORT_ACTION", "Support made a change");
        b("SUPPORT_GRANTED", "Support access allowed");
        b("SUPPORT_OPENED", "Support opened the business");
        b("SUPPORT_STOPPED", "Support access stopped");
        b("TILL_PAYOUT", "Paid out of the till");
        b("WAITER_CLEARED", "Waiter cleared");
        b("WASTE", "Waste");

        WEBSITE.put("VISIT", "Website visit");
        WEBSITE.put("SETUP_REQUEST", "Asked to be set up");
        WEBSITE.put("CONTACT", "Sent a message");
        WEBSITE.put("SIGNUP", "New business signed up");
    }

    /** Turns any code into words: "workspace.new_thing" becomes "Workspace new thing", "PRICE_CHANGE" becomes "Price change". */
    public static String humanise(String code) {
        if (code == null || code.isBlank()) {
            return "Something happened";
        }
        String t = code.replace('.', ' ').replace('_', ' ').trim().toLowerCase(Locale.ROOT);
        return Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    public static String control(String code) {
        String l = CONTROL.get(code);
        return l != null ? l : humanise(code);
    }

    public static String business(String code) {
        String l = BUSINESS.get(code);
        return l != null ? l : humanise(code);
    }

    private static final Map<String, String> SOURCES = Map.of(
            "google_ads", "Google ad", "google_search", "Google search", "facebook", "Facebook", "whatsapp", "WhatsApp",
            "tiktok", "TikTok", "x", "X", "email", "an email", "direct", "a direct visit", "other_site", "another site");

    /** Where a visitor came from, in words. */
    public static String sourceWords(String key, String detail) {
        if (key == null) {
            return "an unknown source";
        }
        if ("other_site".equals(key) && detail != null && !detail.isBlank()) {
            return detail;
        }
        String s = SOURCES.get(key);
        return s != null ? s : humanise(key);
    }

    public static String deviceWords(String device) {
        if (device == null) {
            return null;
        }
        return "desktop".equals(device) ? "computer" : device;
    }

    /** A control-panel entry's detail as short plain text, e.g. "ip 41.209.14.112, password and emailed code, computer". */
    public static String controlSummary(Map<String, Object> detail) {
        if (detail == null || detail.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, Object> e : detail.entrySet()) {
            Object v = e.getValue();
            if (v == null || String.valueOf(v).isBlank()) {
                continue;
            }
            String text = String.valueOf(v);
            if (text.length() > 120) {
                text = text.substring(0, 120) + "...";
            }
            String part = switch (e.getKey()) {
                case "how", "device", "result", "mode" -> text;
                case "ip", "email", "role", "as", "business", "user", "sector" -> e.getKey() + " " + text;
                case "reason" -> "reason: " + text;
                default -> humanise(e.getKey()).toLowerCase(Locale.ROOT) + " " + text;
            };
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(part);
        }
        return out.toString();
    }
}
