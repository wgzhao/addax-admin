package com.wgzhao.addax.admin.service;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * JWT服务类，负责生成、解析和校验JWT令牌。
 * 密钥通过 jwt.secret 配置项注入，生产环境应通过 JWT_SECRET 环境变量覆盖。
 */
@Slf4j
@Component
public class JwtService
{
    /**
     * Rejects abnormally large bearer tokens before parsing to prevent CPU/memory DoS.
     */
    static final int MAX_TOKEN_LENGTH = 16 * 1024;

    private static final long DEFAULT_EXPIRATION_MS = 691_200_000L;

    private final JWSAlgorithm algorithm;

    /**
     * MACSigner and MACVerifier are immutable and thread-safe in nimbus-jose-jwt; reusing them
     * avoids per-request key validation on the hottest authentication path.
     */
    private final JWSSigner signer;
    private final JWSVerifier verifier;

    /**
     * 令牌过期时间（毫秒）
     */
    private final long accessTokenExpiration;

    @Autowired
    public JwtService(
        @Value("${jwt.secret}") String secret,
        @Value("${jwt.expiration}") long accessTokenExpiration
    )
    {
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("JWT secret must not be empty");
        }
        // secret is a raw ASCII string; derive key bytes via UTF-8 encoding
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.algorithm = selectHmacAlgorithm(secretBytes);
        try {
            this.signer = new MACSigner(secretBytes);
            this.verifier = new MACVerifier(secretBytes);
        }
        catch (JOSEException ex) {
            throw new IllegalArgumentException("Failed to initialize JWT HMAC key", ex);
        }
        this.accessTokenExpiration = accessTokenExpiration;
    }

    public JwtService(String secret)
    {
        this(secret, DEFAULT_EXPIRATION_MS);
    }

    /**
     * Matches the key-length to HMAC-SHA mapping previously used by jjwt's Keys.hmacShaKeyFor
     * so existing tokens issued before migrating to nimbus-jose-jwt remain valid.
     */
    private static JWSAlgorithm selectHmacAlgorithm(byte[] secretBytes)
    {
        int bitLength = secretBytes.length * 8;
        if (bitLength < 256) {
            throw new IllegalArgumentException(
                "JWT secret is too short (" + bitLength + " bits); at least 256 bits (32 bytes) are required"
            );
        }
        if (bitLength < 384) {
            return JWSAlgorithm.HS256;
        }
        if (bitLength < 512) {
            return JWSAlgorithm.HS384;
        }
        return JWSAlgorithm.HS512;
    }

    /**
     * Immutable parsed JWT claims decoupled from the underlying JOSE library.
     */
    public record TokenClaims(
        String subject,
        String id,
        Date issuedAt,
        Date expiration,
        List<String> authorities,
        int authVersion,
        Map<String, Object> rawClaims
    )
    {
        public static TokenClaims of(String subject, String id, int authVersion)
        {
            return new TokenClaims(subject, id, null, null, List.of(), authVersion, Map.of());
        }
    }

    public static class JwtValidationException
        extends RuntimeException
    {
        public JwtValidationException(String message)
        {
            super(message);
        }

        public JwtValidationException(String message, Throwable cause)
        {
            super(message, cause);
        }
    }

    public static class JwtExpiredException
        extends JwtValidationException
    {
        public JwtExpiredException(String message)
        {
            super(message);
        }
    }

    /**
     * 提取JWT中的指定声明（如用户名、过期时间等）
     *
     * @param token JWT令牌
     * @param claimsResolver 声明解析函数
     * @param <T> 返回类型
     * @return 声明值
     */
    public <T> T extractClaim(String token, Function<TokenClaims, T> claimsResolver)
    {
        final TokenClaims claims = extractAllClaims(token);
        if (claims == null) {
            return null;
        }
        return claimsResolver.apply(claims);
    }

    /**
     * 生成JWT令牌（仅包含用户名）
     *
     * @param username 用户名
     * @return JWT令牌字符串
     */
    public String generateToken(String username)
    {
        Map<String, Object> claims = new HashMap<>();
        return createToken(claims, username);
    }

    /**
     * 生成JWT令牌（包含角色信息）
     *
     * @param username 用户名
     * @param authorities 角色列表
     * @return JWT令牌字符串
     */
    public String generateToken(String username, List<String> authorities)
    {
        return generateToken(username, authorities, 0);
    }

    /**
     * 生成JWT令牌（包含角色与账号版本）。认证过滤器会用 authVersion 与数据库当前值比较，
     * 这样禁用、删除、改密或改角色后旧令牌立即失效。
     *
     * @param username 用户名
     * @param authorities 角色列表
     * @param authVersion 当前账号版本
     * @return JWT令牌字符串
     */
    public String generateToken(String username, List<String> authorities, int authVersion)
    {
        Map<String, Object> claims = new HashMap<>();
        claims.put("authorities", authorities == null ? List.of() : authorities);
        claims.put("authVersion", authVersion);
        return createToken(claims, username);
    }

    /**
     * 生成JWT令牌（可包含自定义声明）
     *
     * @param claims 自定义声明
     * @param username 用户名
     * @return JWT令牌字符串
     */
    public String createToken(Map<String, Object> claims, String username)
    {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + accessTokenExpiration);

        JWTClaimsSet.Builder claimsBuilder = new JWTClaimsSet.Builder();
        if (claims != null) {
            for (Map.Entry<String, Object> entry : claims.entrySet()) {
                claimsBuilder.claim(entry.getKey(), entry.getValue());
            }
        }
        JWTClaimsSet claimsSet = claimsBuilder
            .jwtID(UUID.randomUUID().toString())
            .subject(username)
            .issueTime(now)
            .expirationTime(expiryDate)
            .build();

        SignedJWT signedJwt = new SignedJWT(new JWSHeader(algorithm), claimsSet);
        try {
            signedJwt.sign(signer);
        }
        catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign JWT token", ex);
        }
        return signedJwt.serialize();
    }

    /**
     * 从请求中解析出JWT令牌（支持 Authorization/Bearer 格式）
     *
     * @param request HTTP请求对象
     * @return JWT令牌字符串或null
     */
    public String resolveToken(HttpServletRequest request)
    {
        String bearerToken = request.getHeader("Authorization");
        if (!StringUtils.hasText(bearerToken)) {
            bearerToken = request.getHeader("authorization");
        }
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }

    /**
     * 提取JWT令牌中的用户名
     *
     * @param token JWT令牌
     * @return 用户名
     */
    public String extractUsername(String token)
    {
        return extractClaim(token, TokenClaims::subject);
    }

    /**
     * 提取JWT中的角色列表。兼容旧 token（没有该 claim 时返回空列表）。
     *
     * @param token JWT令牌
     * @return 角色列表
     */
    public List<String> extractAuthorities(String token)
    {
        TokenClaims claims = extractAllClaims(token);
        if (claims == null) {
            return List.of();
        }
        return claims.authorities();
    }

    /**
     * 提取JWT中的账号版本。旧 token 没有该 claim 时按 0 处理，升级期间不会强制所有人重新登录；
     * 账号版本一旦自增，旧 token 就会被拒绝。
     *
     * <p>Reads from claims the caller already parsed. Authentication runs on every request, so it
     * must not pay for a second signature verification just to read one field.
     *
     * @param claims 已解析的声明
     * @return 账号版本，缺失或非法时为 0
     */
    public int authVersion(TokenClaims claims)
    {
        if (claims == null) {
            return 0;
        }
        return claims.authVersion();
    }

    /**
     * 判断令牌是否已过期
     *
     * @param token JWT令牌
     * @return 是否过期
     */
    public boolean isTokenExpired(String token)
    {
        try {
            TokenClaims claims = parseTokenClaims(token);
            return claims.expiration() != null && !claims.expiration().after(new Date());
        }
        catch (JwtExpiredException ex) {
            return true;
        }
    }

    /**
     * 解析JWT令牌，获取所有声明。调用方须自行处理 JwtValidationException。
     * 令牌过期时抛出 {@link JwtExpiredException}，格式/签名错误时抛出 {@link JwtValidationException}。
     *
     * @param jwtToken JWT令牌
     * @return TokenClaims对象（不会返回 null）
     * @throws JwtExpiredException 令牌已过期
     * @throws JwtValidationException 令牌无效
     */
    public TokenClaims parseTokenClaims(String jwtToken)
    {
        if (!StringUtils.hasText(jwtToken)) {
            throw new IllegalArgumentException("JWT token must not be empty");
        }
        if (jwtToken.length() > MAX_TOKEN_LENGTH) {
            throw new JwtValidationException("JWT token exceeds maximum allowed length");
        }

        log.trace("Verifying and parsing JWT claims");
        final SignedJWT signedJwt;
        try {
            // Only 3-part compact JWS is accepted; 5-part JWE and unsigned tokens are rejected.
            signedJwt = SignedJWT.parse(jwtToken);
        }
        catch (ParseException ex) {
            throw new JwtValidationException("Malformed JWT token", ex);
        }

        JWSHeader header = signedJwt.getHeader();
        if (header.getCustomParam("zip") != null) {
            throw new JwtValidationException("Compressed JWT tokens are not supported");
        }
        if (!algorithm.equals(header.getAlgorithm())) {
            throw new JwtValidationException("Unexpected JWT algorithm: " + header.getAlgorithm());
        }

        final boolean verified;
        try {
            // Always verify MAC signature before parsing the payload JSON.
            verified = signedJwt.verify(verifier);
        }
        catch (JOSEException ex) {
            throw new JwtValidationException("JWT signature verification error", ex);
        }
        if (!verified) {
            throw new JwtValidationException("JWT signature verification failed");
        }

        final JWTClaimsSet claimsSet;
        try {
            claimsSet = signedJwt.getJWTClaimsSet();
        }
        catch (ParseException ex) {
            throw new JwtValidationException("Malformed JWT claims", ex);
        }

        Date now = new Date();
        Date expiration = claimsSet.getExpirationTime();
        if (expiration != null && !expiration.after(now)) {
            throw new JwtExpiredException("JWT token expired at " + expiration);
        }
        Date notBefore = claimsSet.getNotBeforeTime();
        if (notBefore != null && notBefore.after(now)) {
            throw new JwtValidationException("JWT token is not active before " + notBefore);
        }

        Map<String, Object> rawClaims = Collections.unmodifiableMap(new HashMap<>(claimsSet.getClaims()));
        return new TokenClaims(
            claimsSet.getSubject(),
            claimsSet.getJWTID(),
            claimsSet.getIssueTime(),
            expiration,
            extractAuthoritiesFromRaw(rawClaims.get("authorities")),
            extractAuthVersionFromRaw(rawClaims.get("authVersion")),
            rawClaims
        );
    }

    private static List<String> extractAuthoritiesFromRaw(Object raw)
    {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) {
                result.add(String.valueOf(item));
            }
        }
        return Collections.unmodifiableList(result);
    }

    private static int extractAuthVersionFromRaw(Object raw)
    {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw != null) {
            try {
                return Integer.parseInt(String.valueOf(raw));
            }
            catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * 解析JWT令牌，获取所有声明（兼容旧调用，异常时返回 null）
     *
     * @param jwtToken JWT令牌
     * @return TokenClaims对象或null
     */
    private TokenClaims extractAllClaims(String jwtToken)
    {
        try {
            return parseTokenClaims(jwtToken);
        }
        catch (JwtExpiredException ex) {
            log.debug("Expired JWT token: {}", ex.getMessage());
        }
        catch (JwtValidationException ex) {
            log.warn("Invalid JWT token: {}", ex.getMessage());
        }
        catch (IllegalArgumentException ex) {
            log.debug("Empty JWT claims string: {}", ex.getMessage());
        }
        return null;
    }
}
