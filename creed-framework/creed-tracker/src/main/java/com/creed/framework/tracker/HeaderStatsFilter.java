package com.creed.framework.tracker;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Outside every other tracker filter and long before Logbook's: measures the request's headers as the client sent
 * them and keeps the request / response as a {@link RawExchange} request attribute, for the inbound Logbook lines'
 * figures ({@code logbook.InboundFields}).
 *
 * <p>REQUEST dispatches only: the attribute stays on the request through its async / error dispatches.
 */
public class HeaderStatsFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        request.setAttribute(RawExchange.ATTRIBUTE, new RawExchange(request, response));
        chain.doFilter(request, response);
    }
}
