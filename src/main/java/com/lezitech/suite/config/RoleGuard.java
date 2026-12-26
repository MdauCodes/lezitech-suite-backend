package com.lezitech.suite.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lezitech.suite.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Server-side job permissions, matching what each role sees in the app (lib/roles.ts).
 * The first rule whose method and path match decides; the owner may do everything; paths with
 * no rule are open to any signed-in staff member. Finer checks (e.g. refunds, leases, prices)
 * stay in the services as well.
 */
@Configuration
public class RoleGuard implements WebMvcConfigurer, HandlerInterceptor {

    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> READS = Set.of("GET");
    private static final Set<String> ANY = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");

    record Rule(Set<String> methods, Pattern path, Set<String> roles, String what) {
    }

    private static Rule rule(Set<String> methods, String regex, String what, String... roles) {
        return new Rule(methods, Pattern.compile(regex), Set.of(roles), what);
    }

    /** Order matters: specific paths before their general prefix. */
    static final List<Rule> RULES = List.of(
            // People and money settings
            rule(READS, "/api/team/(approvers|till-users|names)", "see who can approve", "MANAGER", "CASHIER", "WAITER", "KITCHEN", "SALES", "STYLIST", "RECEPTION", "ACCOUNTANT"),
            rule(ANY, "/api/team.*", "manage staff", "MANAGER"),
            rule(READS, "/api/attendance/(board|timesheets?)", "see who is at work", "MANAGER", "ACCOUNTANT"),
            rule(ANY, "/api/attendance/(branches|staff|screens)(/.*)?", "set up staff attendance", "MANAGER"),
            rule(ANY, "/api/billing/.*", "see or change the plan", "MANAGER"),
            rule(ANY, "/api/custom-requests", "ask LeziTech to build something", "MANAGER"),
            rule(ANY, "/api/settings/payments.*", "see or change payment and SMS keys"),
            rule(WRITES, "/api/settings.*", "change settings"),
            // Reports with profit and totals
            rule(READS, "/api/reports/sales.*", "see sales reports", "MANAGER", "ACCOUNTANT"),
            rule(READS, "/api/reports/tax.*", "see the tax summary", "MANAGER", "ACCOUNTANT"),
            rule(READS, "/api/reports/back-office.*", "see stock value and money owed", "MANAGER", "ACCOUNTANT", "STOREKEEPER"),
            rule(READS, "/api/activity.*", "see the activity log", "MANAGER", "ACCOUNTANT"),
            rule(ANY, "/api/problems.*", "see or fix system problems", "MANAGER"),
            rule(READS, "/api/reports/customers.*", "see customer and sales-lead reports", "MANAGER", "SALES", "ACCOUNTANT"),
            rule(READS, "/api/reports/commissions.*", "see commissions", "MANAGER", "ACCOUNTANT"),
            rule(WRITES, "/api/reports/commissions.*", "record commission payouts", "MANAGER"),
            rule(READS, "/api/reports/dashboard", "see the home numbers", "MANAGER", "SALES", "ACCOUNTANT"),
            rule(ANY, "/api/(night|menu-report)(/.*)?", "see the night summary", "MANAGER", "ACCOUNTANT"),
            rule(READS, "/api/accounting/.*", "see the accounts", "MANAGER", "ACCOUNTANT"),
            // Catalogue, stock and buying
            rule(WRITES, "/api/(items|categories|suppliers)(/.*)?", "change items or suppliers", "MANAGER", "STOREKEEPER"),
            rule(WRITES, "/api/(locations|floors|tables)(/.*)?", "change places, floors or tables", "MANAGER"),
            rule(WRITES, "/api/stock/use", "record stock used in-house", "MANAGER", "ACCOUNTANT", "STOREKEEPER", "RECEPTION", "STYLIST", "KITCHEN", "WAITER", "CASHIER", "TECHNICIAN"),
            // Counting on a stock-take: any of these can count lines; starting and finishing is checked in the controller.
            rule(ANY, "/api/stock/counts(/.*)?", "count stock", "MANAGER", "ACCOUNTANT", "STOREKEEPER", "CASHIER", "KITCHEN", "RECEPTION"),
            // The nightly bottle count: whoever closes a till can count; costs and history are for managers (checked again in the controller).
            rule(WRITES, "/api/bottle-counts/settings", "change the bottle count rule"),
            rule(WRITES, "/api/bottle-counts/pick", "pick which drinks to count", "MANAGER", "STOREKEEPER"),
            rule(READS, "/api/bottle-counts/history", "see past bottle counts", "MANAGER", "ACCOUNTANT"),
            rule(ANY, "/api/bottle-counts(/.*)?", "count the bottles", "MANAGER", "CASHIER", "WAITER", "SALES", "STYLIST", "RECEPTION", "ACCOUNTANT", "STOREKEEPER"),
            // Empties and loans: cashiers sell, lend and take back; managers and owners count, correct and write off.
            rule(WRITES, "/api/empties/(types(/.*)?|link|setup|count|opening|lost)", "correct counts or write off containers", "MANAGER"),
            rule(WRITES, "/api/empties/supplier", "swap with the supplier", "MANAGER", "STOREKEEPER"),
            rule(WRITES, "/api/empties(/.*)?", "take containers or deposits back", "MANAGER", "CASHIER", "WAITER", "SALES", "RECEPTION"),
            rule(READS, "/api/empties(/.*)?", "see empties and loans", "MANAGER", "CASHIER", "WAITER", "SALES", "RECEPTION", "ACCOUNTANT", "STOREKEEPER"),
            rule(READS, "/api/gas-vat/past", "see past gas VAT figures", "MANAGER"),
            rule(WRITES, "/api/gas-vat(/.*)?", "change VAT on gas refills", "MANAGER"),
            rule(READS, "/api/carcasses(/.*)?", "see carcasses", "MANAGER", "ACCOUNTANT", "STOREKEEPER"),
            rule(WRITES, "/api/carcasses(/.*)?", "receive or cut up carcasses", "MANAGER", "STOREKEEPER"),
            rule(ANY, "/api/(stock|purchases)(/.*)?", "see or change stock and buying", "MANAGER", "ACCOUNTANT", "STOREKEEPER"),
            // Staff ask a manager; only managers see and settle the waiting list (checked again in the controller).
            rule(READS, "/api/approvals/waiting", "see what is waiting for a manager", "MANAGER"),
            rule(WRITES, "/api/approvals/[^/]+/(allow|refuse)", "answer a request", "MANAGER"),
            // Selling
            rule(WRITES, "/api/kitchen/.*", "update the kitchen screen", "MANAGER", "KITCHEN", "WAITER", "RECEPTION", "CASHIER"),
            rule(WRITES, "/api/orders(/.*)?", "take orders or payments", "MANAGER", "CASHIER", "WAITER", "SALES", "STYLIST", "RECEPTION", "ACCOUNTANT"),
            // Everyone who takes payments opens their own till (checking and unlocking till days is decided in ShiftController).
            rule(WRITES, "/api/shifts(/.*)?", "open or close the till", "MANAGER", "CASHIER", "WAITER", "SALES", "STYLIST", "RECEPTION", "ACCOUNTANT"),
            rule(WRITES, "/api/mpesa(/.*)?", "take M-Pesa payments", "MANAGER", "CASHIER", "WAITER", "SALES", "STYLIST", "RECEPTION", "ACCOUNTANT"),
            rule(WRITES, "/api/customers/[^/]+/settle", "record money owed being paid", "MANAGER", "CASHIER", "SALES", "RECEPTION", "ACCOUNTANT"),
            rule(WRITES, "/api/customers(/.*)?", "change customers", "MANAGER", "CASHIER", "WAITER", "SALES", "STYLIST", "RECEPTION", "ACCOUNTANT"),
            // Sales leads
            rule(ANY, "/api/(pipeline|deals|activities)(/.*)?", "use sales leads", "MANAGER", "SALES"),
            // Bookings, rooms, trips, rent
            rule(WRITES, "/api/appointments(/.*)?", "change bookings", "MANAGER", "STYLIST", "CASHIER", "RECEPTION", "SALES"),
            rule(WRITES, "/api/spaces/[^/]+/housekeeping", "update room cleaning", "MANAGER", "RECEPTION"),
            rule(WRITES, "/api/spaces(/.*)?", "change rooms or units", "MANAGER"),
            rule(WRITES, "/api/stays(/.*)?", "change room bookings", "MANAGER", "RECEPTION"),
            rule(WRITES, "/api/rooms/alerts/stop", "see new online bookings", "MANAGER", "RECEPTION"),
            rule(WRITES, "/api/rooms/calendars/[^/]+/sync", "refresh room calendars", "MANAGER", "RECEPTION"),
            rule(WRITES, "/api/rooms(/.*)?", "change room prices, calendars or rules", "MANAGER"),
            rule(ANY, "/api/rooms/register", "see the guest register", "MANAGER", "RECEPTION", "ACCOUNTANT"),
            rule(WRITES, "/api/trips(/.*)?", "change trips", "MANAGER", "SALES"),
            rule(ANY, "/api/property(/.*)?", "manage rent and tenants", "MANAGER", "ACCOUNTANT"),
            // Caretakers and technicians: only the repair jobs given to them (checked again in JobsController).
            rule(ANY, "/api/jobs(/.*)?", "do repair jobs", "MANAGER", "TECHNICIAN"),
            rule(ANY, "/api/meters(/.*)?", "read meters", "MANAGER", "ACCOUNTANT", "TECHNICIAN"),
            rule(ANY, "/api/market(/.*)?", "collect market fees", "MANAGER", "ACCOUNTANT", "COLLECTOR"),
            // Supply rounds: the store loads, the driver accepts and delivers. Being this round's driver is checked in RoundsService.
            rule(ANY, "/api/rounds/settings", "change how returns are weighed"),
            rule(READS, "/api/rounds/[^/]+/handin", "see the hand-in", "MANAGER", "ACCOUNTANT", "RIDER", "STOREKEEPER"),
            rule(WRITES, "/api/rounds/[^/]+/returns", "weigh returns back", "MANAGER", "STOREKEEPER"),
            rule(WRITES, "/api/rounds/[^/]+/count", "count a driver's cash", "MANAGER", "ACCOUNTANT"),
            rule(WRITES, "/api/rounds/[^/]+/settle", "settle a gap"),
            rule(WRITES, "/api/rounds/[^/]+/release", "release a round", "MANAGER"),
            rule(READS, "/api/gaps", "see what does not add up", "MANAGER", "ACCOUNTANT"),
            rule(READS, "/api/rounds", "see the delivery rounds", "MANAGER", "STOREKEEPER", "ACCOUNTANT"),
            rule(READS, "/api/rounds/orders-ready", "see orders ready for a round", "MANAGER"),
            rule(WRITES, "/api/rounds", "plan a delivery round", "MANAGER"),
            rule(READS, "/api/rounds/(?!mine$)[^/]+", "see this round", "MANAGER", "STOREKEEPER", "ACCOUNTANT", "RIDER"),
            rule(WRITES, "/api/rounds/[^/]+/load", "load a round", "MANAGER", "STOREKEEPER"),
            rule(WRITES, "/api/rounds/[^/]+/back", "close a round", "MANAGER", "RIDER"),
            rule(WRITES, "/api/rounds/[^/]+/accept", "accept a load", "RIDER"),
            rule(WRITES, "/api/rounds/stops/[^/]+/email", "change where a delivery is confirmed", "MANAGER"),
            rule(WRITES, "/api/rounds/stops/[^/]+/(arrived|code|cash)", "deliver on a round", "RIDER"),
            // Delivery: riders see their own run sheet (checked again in Delivery); the rest is for the floor team.
            rule(ANY, "/api/delivery(/.*)?", "use deliveries", "MANAGER", "CASHIER", "WAITER", "ACCOUNTANT", "RIDER"));

    private final ObjectMapper json;
    private final AccessPolicy access;

    public RoleGuard(ObjectMapper json, AccessPolicy access) {
        this.json = json;
        this.access = access;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**")
                .excludePathPatterns("/api/auth/**", "/api/public/**", "/api/platform/**", "/api/admin/**", "/api/portal/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        TenantContext.Caller caller = TenantContext.callerOrNull();
        if (caller == null || "OWNER".equals(caller.role())) {
            return true;
        }
        String path = req.getRequestURI();
        Boolean owner = access.screenDecision(caller.tenantId(), caller.role(), req.getMethod(), path);
        if (Boolean.TRUE.equals(owner)) {
            return true;
        }
        if (Boolean.FALSE.equals(owner)) {
            res.setStatus(403);
            res.setContentType("application/json");
            res.getWriter().write(json.writeValueAsString(Map.of("code", "FORBIDDEN",
                    "message", "The owner has not given your job (" + caller.role().toLowerCase() + ") this screen. Ask the owner.")));
            return false;
        }
        for (Rule r : RULES) {
            if (r.methods().contains(req.getMethod()) && r.path().matcher(path).matches()) {
                if (r.roles().contains(caller.role())) {
                    return true;
                }
                res.setStatus(403);
                res.setContentType("application/json");
                res.getWriter().write(json.writeValueAsString(Map.of("code", "FORBIDDEN",
                        "message", "Your job (" + caller.role().toLowerCase() + ") can't " + r.what() + ". Ask the owner or a manager.")));
                return false;
            }
        }
        return true;
    }
}
