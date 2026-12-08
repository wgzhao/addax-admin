package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.common.Roles;
import com.wgzhao.addax.admin.dto.ApiResponse;
import com.wgzhao.addax.admin.dto.AuthRequestDTO;
import com.wgzhao.addax.admin.dto.ChangePasswordDTO;
import com.wgzhao.addax.admin.service.JwtService;
import com.wgzhao.addax.admin.service.UserAuthStateService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.JdbcUserDetailsManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 用户认证接口，提供登录认证功能
 */
@RestController
@CrossOrigin
@RequestMapping("/auth")
@RequiredArgsConstructor
@Slf4j
public class AuthController
{

    /**
     * JWT服务
     */
    private final JwtService jwtService;
    /**
     * Spring Security认证管理器
     */
    private final AuthenticationManager authenticationManager;

    // 注入用于更新密码的 manager 与编码器
    private final UserDetailsService userDetailsService;
    private final PasswordEncoder passwordEncoder;
    private final UserAuthStateService userAuthStateService;
    private final AuditRecorder auditRecorder;

    /**
     * 用户登录认证，返回JWT令牌
     *
     * @param authRequestDTO 登录请求参数
     * @return JWT 令牌或认证失败信息
     */
    @PostMapping("/login")
    public ResponseEntity<ApiResponse<String>> AuthenticateAndGetToken(@Valid @RequestBody AuthRequestDTO authRequestDTO)
    {
        try {
            Authentication authentication = authenticationManager.authenticate(new UsernamePasswordAuthenticationToken(authRequestDTO.username(), authRequestDTO.password()));
            if (authentication.isAuthenticated()) {
                UserAuthStateService.AuthState state = userAuthStateService.load(authRequestDTO.username());
                if (state == null || !state.enabled()) {
                    return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error(401, "账号已禁用或不存在"));
                }
                List<String> authorities = authentication.getAuthorities() == null
                    ? List.of()
                    : authentication.getAuthorities().stream()
                    .map((item) -> normalizeAuthority(item.getAuthority()))
                    .toList();
                String token = jwtService.generateToken(authRequestDTO.username(), authorities, state.authVersion());
                userAuthStateService.markLastLogin(authRequestDTO.username());
                auditRecorder.success("AUTH_LOGIN_SUCCESS", "AUTH", "INFO", "USER",
                    authRequestDTO.username(), authRequestDTO.username(), null, null,
                    Map.of("authorities", authorities), authRequestDTO.username());
                return ResponseEntity.ok(ApiResponse.success(token));
            }
            else {
                auditRecorder.independentFailure("AUTH_LOGIN_FAILED", "AUTH", "WARNING",
                    "USER", authRequestDTO.username(), authRequestDTO.username(),
                    authRequestDTO.username(), "BAD_CREDENTIALS", null,
                    Map.of("reason", "not_authenticated"));
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error(401, "账号或密码不正确"));
            }
        }
        catch (org.springframework.security.core.AuthenticationException ex) {
            // 认证失败（如密码错误或用户不存在）——返回友好消息，而不是让异常传播导致 500
            log.debug("authentication failed for user {}: {}", authRequestDTO.username(), ex.getMessage());
            auditRecorder.independentFailure("AUTH_LOGIN_FAILED", "AUTH", "WARNING",
                "USER", authRequestDTO.username(), authRequestDTO.username(),
                authRequestDTO.username(), "BAD_CREDENTIALS", ex,
                Map.of("reason", "authentication_exception"));
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error(401, "账号或密码不正确"));
        }
        catch (Exception ex) {
            log.error("Unexpected error during authentication for user {}", authRequestDTO.username(), ex);
            auditRecorder.independentFailure("AUTH_LOGIN_FAILED", "AUTH", "WARNING",
                "USER", authRequestDTO.username(), authRequestDTO.username(),
                authRequestDTO.username(), "AUTH_INTERNAL_ERROR", ex,
                Map.of("reason", "internal_error"));
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error(500, "internal error"));
        }
    }

    /**
     * 修改当前登录用户的密码
     * 请求体: { "currentPassword": "old", "newPassword": "new" }
     */
    @PostMapping("/change-password")
    @Transactional
    public ApiResponse<String> changePassword(@RequestBody ChangePasswordDTO dto)
    {
        String username = SecurityContextHolder.getContext().getAuthentication() == null
            ? null
            : SecurityContextHolder.getContext().getAuthentication().getName();

        if (username == null) {
            return ApiResponse.error(401, "unauthenticated");
        }

        // 先验证旧密码是否正确（通过 AuthenticationManager）
        try {
            Authentication auth = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(username, dto.currentPassword())
            );
            if (!auth.isAuthenticated()) {
                auditRecorder.independentFailure("AUTH_PASSWORD_CHANGED", "ACCOUNT", "WARNING",
                    "USER", username, username, username, "CURRENT_PASSWORD_INCORRECT", null,
                    Map.of());
                return ApiResponse.error(403, "current password is incorrect");
            }
        }
        catch (Exception ex) {
            log.debug("Failed to authenticate current password for user {}", username);
            auditRecorder.independentFailure("AUTH_PASSWORD_CHANGED", "ACCOUNT", "WARNING",
                "USER", username, username, username, "CURRENT_PASSWORD_INCORRECT", ex,
                Map.of());
            return ApiResponse.error(403, "current password is incorrect");
        }

        // 校验新密码强度（最小长度示例）
        if (dto.newPassword() == null || dto.newPassword().length() < 6) {
            return ApiResponse.error(400, "new password must be at least 6 characters");
        }

        // 更新密码（使用编码后的密码）
        try {
            var userDetails = userDetailsService.loadUserByUsername(username);
            String encoded = passwordEncoder.encode(dto.newPassword());
            // construct a new UserDetails preserving authorities and flags but with new password
            var updated = org.springframework.security.core.userdetails.User.withUserDetails(userDetails)
                .password(encoded)
                .build();
            ((JdbcUserDetailsManager) userDetailsService).updateUser(updated);
            userAuthStateService.markPasswordChanged(username);
            userAuthStateService.bumpAuthVersion(username);
            auditRecorder.success("AUTH_PASSWORD_CHANGED", "ACCOUNT", "WARNING", "USER",
                username, username, null, null);
            // 在更新后，重新刷新 SecurityContext 中的认证信息为最新（可选）
            SecurityContextHolder.clearContext();
            return ApiResponse.success("password changed");
        }
        catch (Exception ex) {
            log.error("Failed to update password for user {}", username, ex);
            auditRecorder.independentFailure("AUTH_PASSWORD_CHANGED", "ACCOUNT", "WARNING",
                "USER", username, username, username, "PASSWORD_UPDATE_FAILED", ex, Map.of());
            return ApiResponse.error(500, "failed to update password");
        }
    }

    private String normalizeAuthority(String authority)
    {
        return Roles.normalize(authority);
    }
}
