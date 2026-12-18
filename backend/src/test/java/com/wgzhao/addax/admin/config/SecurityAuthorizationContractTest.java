package com.wgzhao.addax.admin.config;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.controller.ClusterController;
import com.wgzhao.addax.admin.controller.SystemEncryptionController;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService.WorkerInfo;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import com.wgzhao.addax.admin.security.SecretMigrationEngine.SecretBucketStats;
import com.wgzhao.addax.admin.security.SecretMigrationService;
import com.wgzhao.addax.admin.security.SecretMigrationService.EncryptionStatusDto;
import com.wgzhao.addax.admin.service.AuthzService;
import com.wgzhao.addax.admin.service.JwtService;
import com.wgzhao.addax.admin.service.UserAuthStateService;
import com.wgzhao.addax.admin.service.UserSourceGrantService;
import io.jsonwebtoken.Claims;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies real {@link SecurityConfiguration} filter-chain authorization rules for
 * {@code GET /system/encryption-status} and role-scoped fields on {@code GET /cluster/nodes}.
 */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@TestPropertySource(properties = {
    "jwt.expiration=3600000",
    "jwt.secret=test-secret-01234567890123456789012345678901"
})
@ContextConfiguration(classes = {
    SecurityConfiguration.class,
    SecurityAuthorizationContractTest.TestWebSecurityConfig.class
})
class SecurityAuthorizationContractTest
{
    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private Filter springSecurityFilterChain;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private UserAuthStateService userAuthStateService;

    @Autowired
    private SecretMigrationService secretMigrationService;

    @Autowired
    private WorkerHeartbeatService workerHeartbeatService;

    @Autowired
    private MasterElectionService masterElectionService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp()
    {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
            .addFilters(springSecurityFilterChain)
            .build();

        when(jwtService.resolveToken(any(HttpServletRequest.class))).thenAnswer(inv -> {
            HttpServletRequest req = inv.getArgument(0);
            String auth = req.getHeader("Authorization");
            return (auth != null && auth.startsWith("Bearer ")) ? auth.substring(7) : null;
        });

        stubJwt("token-admin", "admin-user", "admin");
        stubJwt("token-user", "ops-user", "user");
        stubJwt("token-guest", "viewer-user", "guest");

        SecretBucketStats empty = new SecretBucketStats(0, 0, 0, 0, 0, 0, 0);
        when(secretMigrationService.getEncryptionStatus()).thenReturn(new EncryptionStatusDto(
            "a1b2c3d4", false, null, false, empty, empty, empty, 0, null,
            Map.of("host", SecretMigrationService.HOST_ROTATE_CMD, "docker", SecretMigrationService.DOCKER_ROTATE_CMD)
        ));

        when(masterElectionService.getMasterInstanceId()).thenReturn("inst-1");
        when(workerHeartbeatService.getAliveWorkers()).thenReturn(List.of(
            new WorkerInfo("inst-1", "node-1", 4, 0, 4, 1.0, Map.of(), Map.of(),
                Instant.now(), 2, "a1b2c3d4")
        ));
    }

    private void stubJwt(String token, String username, String role)
    {
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn(username);
        when(claims.getId()).thenReturn("jti-" + username);
        when(jwtService.parseTokenClaims(token)).thenReturn(claims);
        when(jwtService.authVersion(claims)).thenReturn(1);
        when(userAuthStateService.load(username)).thenReturn(
            new UserAuthStateService.AuthState(username, true, 1, role, false));
    }

    @Test
    void encryptionStatusRequiresAdminAuthorityUnderRealSecurityFilterChain() throws Exception
    {
        mockMvc.perform(get("/system/encryption-status"))
            .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/system/encryption-status")
                .header("Authorization", "Bearer token-user"))
            .andExpect(status().isForbidden());

        mockMvc.perform(get("/system/encryption-status")
                .header("Authorization", "Bearer token-guest"))
            .andExpect(status().isForbidden());

        mockMvc.perform(get("/system/encryption-status")
                .header("Authorization", "Bearer token-admin"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.activeKeyFingerprint").value("a1b2c3d4"));
    }

    @Test
    void clusterNodesOmitsEncryptionFingerprintsForNonAdminAndIncludesThemForAdmin() throws Exception
    {
        mockMvc.perform(get("/cluster/nodes")
                .header("Authorization", "Bearer token-user"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes[0].instanceId").value("inst-1"))
            .andExpect(jsonPath("$.nodes[0].secretKeyFingerprint").doesNotExist())
            .andExpect(jsonPath("$.nodes[0].secretCipherVersion").doesNotExist());

        mockMvc.perform(get("/cluster/nodes")
                .header("Authorization", "Bearer token-admin"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes[0].instanceId").value("inst-1"))
            .andExpect(jsonPath("$.nodes[0].secretKeyFingerprint").value("a1b2c3d4"))
            .andExpect(jsonPath("$.nodes[0].secretCipherVersion").value(2));
    }

    @Configuration
    @EnableWebMvc
    static class TestWebSecurityConfig
    {
        @Bean
        ObjectMapper objectMapper()
        {
            return JsonMapper.builder().build();
        }

        @Bean
        DataSource dataSource()
        {
            return mock(DataSource.class);
        }

        @Bean
        JwtService jwtService()
        {
            return mock(JwtService.class);
        }

        @Bean
        UserAuthStateService userAuthStateService()
        {
            return mock(UserAuthStateService.class);
        }

        @Bean
        AuditRecorder auditRecorder()
        {
            return mock(AuditRecorder.class);
        }

        @Bean
        JwtFilter jwtFilter(JwtService jwtService, UserAuthStateService userAuthStateService, AuditRecorder auditRecorder)
        {
            return new JwtFilter(jwtService, userAuthStateService, auditRecorder);
        }

        @Bean
        CustomAuthenticationEntryPoint customAuthenticationEntryPoint(ObjectMapper mapper, AuditRecorder auditRecorder)
        {
            return new CustomAuthenticationEntryPoint(mapper, auditRecorder);
        }

        @Bean
        CustomAccessDeniedHandler customAccessDeniedHandler(ObjectMapper mapper, AuditRecorder auditRecorder)
        {
            return new CustomAccessDeniedHandler(mapper, auditRecorder);
        }

        @Bean
        SecretMigrationService secretMigrationService()
        {
            return mock(SecretMigrationService.class);
        }

        @Bean
        WorkerHeartbeatService workerHeartbeatService()
        {
            return mock(WorkerHeartbeatService.class);
        }

        @Bean
        MasterElectionService masterElectionService()
        {
            return mock(MasterElectionService.class);
        }

        @Bean
        AuthzService authzService()
        {
            return new AuthzService(mock(UserSourceGrantService.class), mock(EtlTableRepo.class));
        }

        @Bean
        SystemEncryptionController systemEncryptionController(SecretMigrationService secretMigrationService)
        {
            return new SystemEncryptionController(secretMigrationService);
        }

        @Bean
        ClusterController clusterController(
            WorkerHeartbeatService heartbeatService,
            MasterElectionService electionService,
            AuthzService authzService)
        {
            return new ClusterController(heartbeatService, electionService, authzService);
        }
    }
}
