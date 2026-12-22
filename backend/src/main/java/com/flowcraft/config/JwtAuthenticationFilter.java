package com.flowcraft.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Pattern SSE_STREAM_URI = Pattern.compile("^/api/v1/executions/(\\d+)/stream$");

    private final JwtTokenProvider jwtTokenProvider;
    private final SseTicketService sseTicketService;

    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider) {
        this(jwtTokenProvider, null);
    }

    @Autowired
    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider, SseTicketService sseTicketService) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.sseTicketService = sseTicketService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            resolveAuthenticatedUser(request).ifPresent(user -> {
                var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + user.role()));
                var authentication = new UsernamePasswordAuthenticationToken(user, null, authorities);
                SecurityContextHolder.getContext().setAuthentication(authentication);
            });
        }
        filterChain.doFilter(request, response);
    }

    private Optional<SecurityUser> resolveAuthenticatedUser(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith("Bearer ")) {
            String bearer = header.substring(7).trim();
            if (!bearer.isEmpty()) {
                return jwtTokenProvider.parseToken(bearer);
            }
        }

        // Browser EventSource cannot set Authorization headers; accept only short-lived single-use SSE tickets
        // bound to the exact executionId on GET /api/v1/executions/{id}/stream (never long-lived JWT in URL)
        if (sseTicketService != null && "GET".equalsIgnoreCase(request.getMethod()) && request.getRequestURI() != null) {
            Matcher matcher = SSE_STREAM_URI.matcher(request.getRequestURI());
            if (matcher.matches()) {
                String ticket = request.getParameter("ticket");
                if (ticket != null && !ticket.isBlank()) {
                    try {
                        Long executionId = Long.parseLong(matcher.group(1));
                        return sseTicketService.consumeTicket(ticket.trim(), executionId);
                    } catch (NumberFormatException ignored) {
                        return Optional.empty();
                    }
                }
            }
        }
        return Optional.empty();
    }
}
