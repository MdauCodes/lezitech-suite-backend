package com.lezitech.suite.sector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Car washes now get a walk-in queue ("Car queue") on the bookings screen. A business keeps the screens saved at
 * sign-up, so car washes that signed up before are given the screen and the walk-ins switch here, once per start.
 * It changes nothing the second time. Done at start-up instead of as a Flyway migration so it can't jump ahead of
 * migration numbers other work has taken but not yet shipped.
 */
@Component
class CarWashQueueFix {

    private static final Logger log = LoggerFactory.getLogger(CarWashQueueFix.class);
    private final JdbcTemplate jdbc;

    CarWashQueueFix(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void giveExistingCarWashesTheirQueue() {
        try {
            int n = jdbc.update("""
                    UPDATE tenants
                    SET settings = jsonb_set(
                            jsonb_set(settings, '{features,walkIns}', 'true'::jsonb, true),
                            '{modules}',
                            CASE WHEN settings->'modules' @> '["bookings"]'::jsonb THEN settings->'modules'
                                 ELSE coalesce(settings->'modules', '[]'::jsonb) || '["bookings"]'::jsonb END,
                            true)
                    WHERE lower(coalesce(sub_sector, '')) IN ('car wash', 'car-wash')
                      AND jsonb_typeof(settings->'features') = 'object'
                      -- Only businesses never given it: an owner who later turns the screen off keeps it off.
                      AND settings->'features'->'walkIns' IS NULL
                    """);
            if (n > 0) {
                log.info("Car queue switched on for {} car wash business(es) that signed up before it existed", n);
            }
        } catch (RuntimeException e) {
            log.warn("Could not switch on the car queue for older car washes: {}", e.getMessage());
        }
    }
}
