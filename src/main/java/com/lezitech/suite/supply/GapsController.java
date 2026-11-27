package com.lezitech.suite.supply;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** What does not add up. Who may see it is set in RoleGuard. */
@RestController
@RequestMapping("/api/gaps")
public class GapsController {

    private final GapsService gaps;

    public GapsController(GapsService gaps) {
        this.gaps = gaps;
    }

    @GetMapping
    public Map<String, Object> get(@RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        return gaps.gaps(from, to);
    }
}
