package com.wgzhao.addax.admin.config;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.audit.AuditRequestFilter;
import com.wgzhao.addax.admin.service.JwtService;
import com.wgzhao.addax.admin.service.UserAuthStateService;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

@Slf4j
@Component
public class JwtFilter
    extends OncePerRequestFilter
{
    private static final long DEFAULT_DENIED_AUDIT_THROTTLE_MS = 60_000L;
    private static final int MAX_THROTTLE_ENTRIES = 10_000;

    private final JwtService jwtService;
    private final UserAuthStateService userAuthStateService;
    private final AuditRecorder auditRecorder;
    private final long deniedAuditThrottleMs;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, Long> deniedAuditLastLoggedAt = new ConcurrentHashMap<>();

    @Autowired
    public JwtFilter(
        JwtService jwtService,
        UserAuthStateService userAuthStateService,
        AuditRecorder auditRecorder
    )
    {
        this(jwtService, userAuthStateService, auditRecorder, DEFAULT_DENIED_AUDIT_THROTTLE_MS,
            System::currentTimeMillis);
    }

    JwtFilter(
        JwtService jwtService,
        UserAuthStateService userAuthStateService,
        AuditRecorder auditRecorder,
        long deniedAuditThrottleMs,
        LongSupplier clock
    )
    {
        this.jwtService = jwtService;
        this.userAuthStateService = userAuthStateService;
        this.auditRecorder = auditRecorder;
        this.deniedAuditThrottleMs = deniedAuditThrottleMs;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(
        @NonNull HttpServletRequest request,
        @NonNull HttpServletResponse response,
        @NonNull FilterChain filterChain
    )
        throws ServletException, IOException
    {
        String token = jwtService.resolveToken(request);

        if (token == null) {
            filterChain.doFilter(request, response);
            return;
        }

        Claims claims;
        try {
            claims = jwtService.parseTokenClaims(token);
        }
        catch (ExpiredJwtException ex) {
            log.debug("JWT token expired for request {}", request.getRequestURI());
            auditRecorder.independentFailure("AUTH_TOKEN_REJECTED", "AUTH", "WARNING",
                "API", null, request.getRequestURI(), null, "TOKEN_EXPIRED", ex,
                Map.of("reason", "expired"));
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"message\":\"token 已过期\"}");
            return;
        }
        catch (JwtException | IllegalArgumentException ex) {
            log.debug("Invalid JWT token for request {}: {}", request.getRequestURI(), ex.getMessage());
            auditRecorder.independentFailure("AUTH_TOKEN_REJECTED", "AUTH", "WARNING",
                "API", null, request.getRequestURI(), null, "TOKEN_INVALID", ex,
                Map.of("reason", "invalid"));
            filterChain.doFilter(request, response);
            return;
        }

        String username = claims.getSubject();
        if (username == null || username.isBlank()) {
            auditRecorder.independentFailure("AUTH_TOKEN_REJECTED", "AUTH", "WARNING",
                "API", null, request.getRequestURI(), null, "TOKEN_SUBJECT_MISSING", null,
                Map.of("reason", "missing_subject"));
            filterChain.doFilter(request, response);
            return;
        }

        log.debug("Authenticated user={} for request {}", username, request.getRequestURI());
        UserAuthStateService.AuthState state = userAuthStateService.load(username);
        if (state == null || !state.enabled()) {
            auditRecorder.independentFailure("AUTH_TOKEN_REJECTED", "AUTH", "WARNING",
                "API", null, request.getRequestURI(), null,
                state == null ? "ACCOUNT_NOT_FOUND" : "ACCOUNT_DISABLED", null,
                Map.of("reason", state == null ? "not_found" : "disabled"));
            writeUnauthorized(response, state == null ? "账号不存在" : "账号已被禁用");
            return;
        }
        if (jwtService.authVersion(claims) != state.authVersion()) {
            auditRecorder.independentFailure("AUTH_TOKEN_REJECTED", "AUTH", "WARNING",
                "API", null, request.getRequestURI(), null, "ACCOUNT_CHANGED", null,
                Map.of("reason", "auth_version_changed"));
            writeUnauthorized(response, "登录状态已失效，请重新登录");
            return;
        }

        request.setAttribute(AuditRequestFilter.JWT_ID_ATTRIBUTE, claims.getId());
        List<SimpleGrantedAuthority> authorities =
            List.of(new SimpleGrantedAuthority(state.role()));

        UsernamePasswordAuthenticationToken authenticationToken =
            new UsernamePasswordAuthenticationToken(username, null, authorities);

        authenticationToken.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

        // Block business API access until accounts flagged for password rotation finish updating
        // their credentials, so callers cannot bypass the frontend guard with a valid JWT.
        if (state.mustChangePassword() && !isAllowedDuringPasswordChange(request)) {
            if (shouldRecordPasswordChangeDeniedAudit(username)) {
                SecurityContextHolder.getContext().setAuthentication(authenticationToken);
                try {
                    auditRecorder.denied("PASSWORD_CHANGE_REQUIRED", "SECURITY", "WARNING", "API",
                        username, "Password change required before accessing business API",
                        Map.of(
                            "method", request.getMethod(),
                            "path", request.getRequestURI()
                        ));
                }
                finally {
                    SecurityContextHolder.clearContext();
                }
            }
            writePasswordChangeRequired(response);
            return;
        }

        SecurityContextHolder.getContext().setAuthentication(authenticationToken);
        filterChain.doFilter(request, response);
    }

    static boolean isAllowedDuringPasswordChange(HttpServletRequest request)
    {
        String method = request.getMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            return true;
        }
        String path = normalizeRequestPath(request);
        if ("GET".equalsIgnoreCase(method) && "/users/me".equals(path)) {
            return true;
        }
        return "POST".equalsIgnoreCase(method)
            && ("/auth/change-password".equals(path)
                || "/auth/logout".equals(path)
                || "/auth/login".equals(path));
    }

    private static String normalizeRequestPath(HttpServletRequest request)
    {
        String uri = request.getRequestURI();
        if (uri == null || uri.isEmpty()) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        while (uri.length() > 1 && uri.endsWith("/")) {
            uri = uri.substring(0, uri.length() - 1);
        }
        return uri;
    }

    /**
     * Throttles per-user PASSWORD_CHANGE_REQUIRED audit writes so polling scripts or stale tabs
     * cannot flood the audit table with repeated denial rows.
     */
    private boolean shouldRecordPasswordChangeDeniedAudit(String username)
    {
        long now = clock.getAsLong();
        if (deniedAuditLastLoggedAt.size() > MAX_THROTTLE_ENTRIES) {
            deniedAuditLastLoggedAt.entrySet()
                .removeIf(entry -> now - entry.getValue() >= deniedAuditThrottleMs);
        }
        boolean[] shouldLog = {false};
        deniedAuditLastLoggedAt.compute(username, (key, lastLoggedAt) -> {
            if (lastLoggedAt == null || now - lastLoggedAt >= deniedAuditThrottleMs) {
                shouldLog[0] = true;
                return now;
            }
            return lastLoggedAt;
        });
        return shouldLog[0];
    }

    private void writeUnauthorized(HttpServletResponse response, String message)
        throws IOException
    {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"message\":\"" + message + "\"}");
    }

    private void writePasswordChangeRequired(HttpServletResponse response)
        throws IOException
    {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(
            "{\"code\":403,\"errorCode\":\"PASSWORD_CHANGE_REQUIRED\"," +
            "\"message\":\"首次登录必须修改默认密码，请先修改密码后再继续使用\"}"
        );
    }
}
