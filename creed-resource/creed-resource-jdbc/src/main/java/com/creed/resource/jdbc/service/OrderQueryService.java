package com.creed.resource.jdbc.service;

import com.creed.resource.jdbc.api.dto.GroupBy;
import com.creed.resource.jdbc.api.dto.OrderSearchRequest;
import com.creed.resource.jdbc.api.dto.PageResponse;
import com.creed.resource.jdbc.domain.OrderDetail;
import com.creed.resource.jdbc.domain.OrderQueries;
import com.creed.resource.jdbc.domain.OrderRow;
import com.creed.resource.jdbc.domain.OrderStat;
import com.creed.resource.jdbc.sql.SqlLike;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Request → template parameters. Only what the request carries goes into the map (the templates test presence with
 * {@code ??}), already in the form the SQL needs: the LIKE pattern escaped, the page as LIMIT / OFFSET.
 *
 * <p>Read-only transactions: on PostgreSQL a {@code BEGIN READ ONLY} - a statement that writes fails even if a
 * template ever tried to - and count + page see one snapshot.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OrderQueryService {

    private final OrderQueries queries;

    public PageResponse<OrderRow> search(OrderSearchRequest request) {
        Map<String, Object> params = new HashMap<>();
        putIfPresent(params, "status", request.status());
        putIfPresent(params, "customerLike", SqlLike.contains(request.customer()));
        if (request.ids() != null && !request.ids().isEmpty()) {
            params.put("ids", request.ids());
        }
        putIfPresent(params, "from", request.from());
        putIfPresent(params, "to", request.to());
        putIfPresent(params, "minAmount", request.minAmount());

        long total = queries.count(params);
        int page = request.pageOrDefault();
        int size = request.sizeOrDefault();
        if (total == 0 || (long) page * size >= total) {
            return new PageResponse<>(List.of(), total, page, size);
        }
        putIfPresent(params, "sort", request.sort());
        putIfPresent(params, "direction", request.direction());
        params.put("limit", size);
        params.put("offset", page * size);
        return new PageResponse<>(queries.search(params), total, page, size);
    }

    public Optional<OrderDetail> findById(long id) {
        return queries.findById(id);
    }

    public List<OrderStat> stats(GroupBy groupBy, OffsetDateTime from, OffsetDateTime to, boolean excludeCancelled) {
        Map<String, Object> params = new HashMap<>();
        params.put("groupBy", groupBy.name());
        putIfPresent(params, "from", from);
        putIfPresent(params, "to", to);
        params.put("excludeCancelled", excludeCancelled);
        return queries.stats(params);
    }

    private static void putIfPresent(Map<String, Object> params, String name, Object value) {
        if (value != null) {
            params.put(name, value);
        }
    }
}
