package com.creed.resource.jdbc.api;

import com.creed.resource.jdbc.api.dto.OrderSearchRequest;
import com.creed.resource.jdbc.api.dto.PageResponse;
import com.creed.resource.jdbc.domain.OrderDetail;
import com.creed.resource.jdbc.domain.OrderRow;
import com.creed.resource.jdbc.service.OrderQueryService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/orders")
@RequiredArgsConstructor
public class OrderController {

    private final OrderQueryService service;

    @GetMapping
    public PageResponse<OrderRow> search(@Valid @ModelAttribute OrderSearchRequest request) {
        return service.search(request);
    }

    @GetMapping("/{id}")
    public OrderDetail byId(@PathVariable long id) {
        return service.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no order " + id));
    }
}
