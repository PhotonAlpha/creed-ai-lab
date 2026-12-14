package com.creed.resource.jdbc.api;

import com.creed.resource.jdbc.api.dto.GroupBy;
import com.creed.resource.jdbc.domain.OrderStat;
import com.creed.resource.jdbc.service.OrderQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;

@RestController
@RequestMapping("/reports")
@RequiredArgsConstructor
public class ReportController {

    private final OrderQueryService service;

    /** {@code groupBy=STATUS|TIER} (an unknown value is a 400 before any SQL); {@code from} inclusive, {@code to} exclusive. */
    @GetMapping("/order-stats")
    public List<OrderStat> orderStats(
            @RequestParam(defaultValue = "STATUS") GroupBy groupBy,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(defaultValue = "false") boolean excludeCancelled) {
        return service.stats(groupBy, from, to, excludeCancelled);
    }
}
