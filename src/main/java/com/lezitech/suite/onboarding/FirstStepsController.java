package com.lezitech.suite.onboarding;

import com.lezitech.suite.common.Db;
import com.lezitech.suite.empties.Empties;
import com.lezitech.suite.empties.GasRefills;
import com.lezitech.suite.integrations.IntegrationService;
import com.lezitech.suite.sector.SectorCatalog;
import com.lezitech.suite.tenant.TenantContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The first-day checklist: a few steps that get a new business really working, each ticking itself as soon as it's
 * done (nothing to tick by hand). The steps fit the kind of business: shops and restaurants sell, landlords let units.
 */
@RestController
@Transactional
public class FirstStepsController {

    private final Db db;
    private final IntegrationService integrations;
    private final SectorCatalog sectors;

    private final Empties empties;

    public FirstStepsController(Db db, IntegrationService integrations, SectorCatalog sectors, Empties empties) {
        this.empties = empties;
        this.db = db;
        this.integrations = integrations;
        this.sectors = sectors;
    }

    private boolean yes(String sql, Object... params) {
        return Boolean.TRUE.equals(db.value(sql, Boolean.class, params));
    }

    /** A step: what it is, why it matters, where it's done, the button's words (verb + what), and whether it's done. */
    private static Map<String, Object> step(String key, String title, String why, String to, String action, boolean done) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("key", key);
        s.put("title", title);
        s.put("why", why);
        s.put("to", to);
        s.put("action", action);
        s.put("done", done);
        return s;
    }

    /** Refill shops: until the cylinders and bottles are counted, nothing missing can be noticed. */
    private void countStep(List<Map<String, Object>> steps) {
        if (!empties.enabled()) {
            return;
        }
        boolean gas = yes("SELECT exists(SELECT 1 FROM container_types WHERE kind = 'CYLINDER')");
        boolean water = yes("SELECT exists(SELECT 1 FROM container_types WHERE kind <> 'CYLINDER')");
        if (!gas && !water) {
            return;
        }
        String title = gas && water ? "Count your cylinders and bottles" : gas ? "Count your gas cylinders" : "Count your water bottles";
        steps.add(step("empties", title, "Type how many are full and how many are empty in the shop now. Until then the Empties and loans page says \"Not counted yet\" and Busynez can't tell when one is missing.",
                "/empties", title, yes("SELECT exists(SELECT 1 FROM container_moves WHERE place = 'EMPTY' AND reason IN ('OPENING', 'COUNT'))")));
    }

    /** A VAT shop whose gas refills still carry VAT. Stays, ticked, once they have been set to 0% from here. */
    private void gasVatStep(List<Map<String, Object>> steps) {
        if (!yes("SELECT coalesce(settings->'tax'->>'regime', '') = 'VAT' FROM tenants WHERE id = :t")) {
            return;
        }
        boolean charged = GasRefills.list(db).stream().anyMatch(i -> ((java.math.BigDecimal) i.get("rate")).signum() > 0);
        if (charged || yes("SELECT exists(SELECT 1 FROM activity_log WHERE tenant_id = :t AND kind = 'GAS_VAT_ZERO')")) {
            steps.add(step("gas-vat", "Set your gas refills to 0% VAT", "Cooking gas refills carry 0% VAT. Your prices stay the same and past sales are not touched.",
                    "/items", "Set my gas refills to 0% VAT", !charged));
        }
    }

    @GetMapping("/api/first-steps")
    public Map<String, Object> steps() {
        Map<String, Object> t = db.one("Business", "SELECT sector, sub_sector, logo_url, settings->>'kraPin' AS kra, settings->>'samplesUntil' AS samples_until, settings->>'samplesRemovedAt' AS removed FROM tenants WHERE id = :t");
        String sector = (String) t.get("sector");
        String until = (String) t.get("samplesUntil");
        boolean property = "property".equals(sector);
        // "Own" means added after the samples (or anything, when they started without samples).
        String own = until == null ? "true" : "created_at > cast(:u as timestamptz)";
        Object[] p = {"u", until};
        List<Map<String, Object>> steps = new ArrayList<>();
        boolean hotel = "hotel".equals(sector), tours = "tours".equals(sector), services = "services".equals(sector);
        boolean hasTill = false;
        try {
            for (var m : sectors.get(sector, (String) t.get("subSector")).path("modules")) {
                hasTill |= "pos".equals(m.asText());
            }
        } catch (RuntimeException ignored) { /* unknown sector: no till step */ }
        if (hotel) {
            steps.add(step("rooms", "Add your rooms", "Guests are booked into a room, so every room needs a name and a price per night.", "/rooms", "Add my rooms",
                    yes("SELECT exists(SELECT 1 FROM spaces WHERE " + own + ")", p)));
        } else if (property) {
            steps.add(step("units", "Add your own units or stalls", "So every rent bill, notice and repair belongs to the right place.", "/property", "Add my units",
                    yes("SELECT exists(SELECT 1 FROM spaces WHERE " + own + ")", p)));
            steps.add(step("tenants", "Add a tenant and their lease", "Busynez then bills their rent every month and reminds them by email.", "/property", "Add a tenant and lease",
                    yes("SELECT exists(SELECT 1 FROM leases WHERE " + own + ")", p)));
        } else {
            // The business's own word for what it sells: Menu, Services & products, Packages & extras...
            String what = "Products";
            try {
                String w = sectors.get(sector, (String) t.get("subSector")).path("terms").path("items").asText("");
                if (!w.isBlank()) what = w;
            } catch (RuntimeException ignored) { /* unknown sector: keep "Products" */ }
            String lower = what.toLowerCase();
            boolean menu = lower.equals("menu");
            steps.add(step("items", menu ? "Add your own menu" : "Add your own " + lower,
                    "Type them one by one or copy them from Excel. The till sells what's here.", "/items",
                    menu ? "Add my menu" : "Add my " + lower,
                    yes("SELECT exists(SELECT 1 FROM items WHERE kind NOT IN ('INGREDIENT', 'BATCH') AND " + own + ")", p)));
            countStep(steps);
            gasVatStep(steps);
            if (tours) {
                steps.add(step("trip", "Add your first trip", "A trip is a date, a vehicle and seats for one of your packages. Guests book seats on it.", "/trips", "Add my first trip",
                        yes("SELECT exists(SELECT 1 FROM trips WHERE " + own + ")", p)));
            }
        }
        // The logo only: a KRA PIN is never required (many small businesses don't have or need one on receipts).
        steps.add(step("details", "Add your logo", "It appears on receipts, bills and the emails your customers get. Have a KRA PIN? You can add it there too, but you don't need one.", "/settings", "Add my logo",
                t.get("logoUrl") != null));
        steps.add(step("mpesa", "Connect your M-Pesa till or paybill", "Customers then pay with a prompt on their phone and it's matched to the bill by itself.", "/settings", "Connect my M-Pesa",
                integrations.tillAccount(TenantContext.tenantId()).isPresent()));
        steps.add(step("staff", "Add your staff and give each a PIN", "Each person signs in with their own PIN, so you see who sold what.", "/team", "Add a staff member",
                yes("SELECT count(*) > 1 FROM users WHERE tenant_id = :t AND active")));
        // Which of the business's screens this kind of business has (salons take bookings, service firms send quotes).
        boolean bookings = false, quotes = false;
        try {
            for (var m : sectors.get(sector, (String) t.get("subSector")).path("modules")) {
                bookings |= "bookings".equals(m.asText());
                quotes |= "quotes".equals(m.asText());
            }
        } catch (RuntimeException ignored) { /* unknown sector: no extra steps */ }
        if (hotel) {
            steps.add(step("booking", "Take your first room booking", "Pick a room and the dates. Busynez keeps the room chart so no room is booked twice.", "/rooms", "Add my first booking",
                    yes("SELECT exists(SELECT 1 FROM stays WHERE " + own + ")", p)));
            if (hasTill) {
                steps.add(step("till", "Open your till for the day", "For the food and drinks you sell. Count the cash in the drawer to start, so Busynez can tell you at closing whether the cash matches.", "/pos", "Open the till",
                        yes("SELECT exists(SELECT 1 FROM shifts WHERE tenant_id = :t)")));
            }
        } else if (tours) {
            steps.add(step("booking", "Take your first booking", "Add a guest to one of your trips. Busynez counts the seats left and keeps the passenger list.", "/trips", "Add my first booking",
                    yes("SELECT exists(SELECT 1 FROM trip_bookings WHERE " + own + ")", p)));
        } else if (!property) {
            // Each day starts by counting the cash in the drawer: said here first, so it isn't a surprise at the first sale.
            if (!services) {
                steps.add(step("till", "Open your till for the day", "Count the cash in the drawer to start. Counting at the start is what lets Busynez tell you at closing time whether the cash matches what was sold.", "/pos", "Open the till",
                        yes("SELECT exists(SELECT 1 FROM shifts WHERE tenant_id = :t)")));
            }
            if (bookings) {
                steps.add(step("booking", "Take your first booking", "Clients book a time with you, and Busynez keeps the day's diary so nobody is double-booked.", "/bookings", "Add my first booking",
                        yes("SELECT exists(SELECT 1 FROM appointments WHERE " + own + ")", p)));
            } else if (quotes) {
                steps.add(step("quote", "Send your first quote", "Tell a customer the price before the work starts. When they say yes, turn it into a bill in one tap.", "/quotes", "Send my first quote",
                        yes("SELECT exists(SELECT 1 FROM orders WHERE kind = 'QUOTE' AND " + own + ")", p)));
            }
            steps.add(services
                    ? step("sale", "Get your first payment", "When a customer pays, record it here. That's Busynez working for you.", "/pos", "Take a payment",
                            yes("SELECT exists(SELECT 1 FROM orders WHERE status IN ('PAID', 'CREDIT') AND kind = 'SALE' AND " + own + ")", p))
                    : step("sale", "Make your first real sale", "Sell something and take the money. That's Busynez working for you.", "/pos", "Make a sale",
                            yes("SELECT exists(SELECT 1 FROM orders WHERE status IN ('PAID', 'CREDIT') AND kind = 'SALE' AND " + own + ")", p)));
        }
        if (until != null || t.get("removed") != null) {
            steps.add(step("samples", "Remove the samples", "Once your own are in, clear the examples in one tap so reports show only your business.", "/items", "Remove the samples",
                    t.get("removed") != null));
        }
        long done = steps.stream().filter(s -> Boolean.TRUE.equals(s.get("done"))).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("steps", steps);
        out.put("done", done);
        out.put("total", steps.size());
        out.put("finished", done == steps.size());
        return out;
    }
}
