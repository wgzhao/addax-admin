package com.wgzhao.addax.admin.service;

import com.nimbusds.jose.EncryptionMethod;
import com.nimbusds.jose.JWEAlgorithm;
import com.nimbusds.jose.JWEHeader;
import com.nimbusds.jose.JWEObject;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.DirectEncrypter;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtServiceTest
{
    private static final String SECRET_HS256 = "4017CCCC60E17DE5C84CF03C6CBE559413EA1606"; // 40 bytes -> HS256
    private static final String SECRET_HS384 = "0123456789abcdef0123456789abcdef0123456789abcdef"; // 48 bytes -> HS384
    private static final String SECRET_HS512 =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"; // 64 bytes -> HS512

    @Test
    void generatesAndParsesSignedTokenRoundTrip()
    {
        JwtService service = new JwtService(SECRET_HS256, 60_000L);
        String token = service.generateToken("alice", List.of("admin", "ops"), 3);

        JwtService.TokenClaims claims = service.parseTokenClaims(token);
        assertEquals("alice", claims.subject());
        assertNotNull(claims.id());
        assertEquals(List.of("admin", "ops"), claims.authorities());
        assertEquals(3, service.authVersion(claims));
        assertEquals("alice", service.extractUsername(token));
        assertEquals(List.of("admin", "ops"), service.extractAuthorities(token));
        assertFalse(service.isTokenExpired(token));
    }

    @Test
    void selectsHmacAlgorithmBySecretLengthForJjwtCompatibility()
        throws Exception
    {
        JwtService hs256 = new JwtService(SECRET_HS256, 60_000L);
        JwtService hs384 = new JwtService(SECRET_HS384, 60_000L);
        JwtService hs512 = new JwtService(SECRET_HS512, 60_000L);

        assertEquals(JWSAlgorithm.HS256, SignedJWT.parse(hs256.generateToken("u")).getHeader().getAlgorithm());
        assertEquals(JWSAlgorithm.HS384, SignedJWT.parse(hs384.generateToken("u")).getHeader().getAlgorithm());
        assertEquals(JWSAlgorithm.HS512, SignedJWT.parse(hs512.generateToken("u")).getHeader().getAlgorithm());
    }

    @Test
    void rejectsWeakSecretShorterThan256Bits()
    {
        assertThrows(IllegalArgumentException.class, () -> new JwtService("too-short-secret", 60_000L));
    }

    @Test
    void throwsExpiredExceptionForExpiredToken()
    {
        JwtService expiredService = new JwtService(SECRET_HS256, -1_000L);
        String token = expiredService.generateToken("alice");

        assertThrows(JwtService.JwtExpiredException.class, () -> expiredService.parseTokenClaims(token));
        assertTrue(expiredService.isTokenExpired(token));
        assertNull(expiredService.extractUsername(token));
    }

    @Test
    void rejectsTamperedOrWrongKeyToken()
    {
        JwtService issuer = new JwtService(SECRET_HS256, 60_000L);
        JwtService other = new JwtService("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", 60_000L);
        String token = issuer.generateToken("alice");

        assertThrows(JwtService.JwtValidationException.class, () -> other.parseTokenClaims(token));

        String[] parts = token.split("\\.");
        String tampered = parts[0] + "." + parts[1] + ".invalidsignature";
        assertThrows(JwtService.JwtValidationException.class, () -> issuer.parseTokenClaims(tampered));
    }

    @Test
    void rejectsJweEncryptedAndCompressedTokens()
        throws Exception
    {
        JwtService service = new JwtService(SECRET_HS256, 60_000L);

        // Craft a 5-part JWE with DEFLATE compression (the CVE-2026-142242 attack surface).
        byte[] aes256Key = SECRET_HS256.substring(0, 32).getBytes(StandardCharsets.UTF_8);
        JWEHeader jweHeader = new JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM)
            .compressionAlgorithm(com.nimbusds.jose.CompressionAlgorithm.DEF)
            .build();
        JWEObject jwe = new JWEObject(jweHeader, new Payload("{\"sub\":\"alice\"}"));
        jwe.encrypt(new DirectEncrypter(aes256Key));
        String jweToken = jwe.serialize();

        assertThrows(JwtService.JwtValidationException.class, () -> service.parseTokenClaims(jweToken));
    }

    @Test
    void rejectsJwsWithZipHeader()
        throws Exception
    {
        JwtService service = new JwtService(SECRET_HS256, 60_000L);
        JWSHeader headerWithZip = new JWSHeader.Builder(JWSAlgorithm.HS256)
            .customParam("zip", "DEF")
            .build();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
            .subject("alice")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000L))
            .build();
        SignedJWT signed = new SignedJWT(headerWithZip, claims);
        signed.sign(new MACSigner(SECRET_HS256.getBytes(StandardCharsets.UTF_8)));

        assertThrows(JwtService.JwtValidationException.class, () -> service.parseTokenClaims(signed.serialize()));
    }

    @Test
    void rejectsUnsignedPlainJwtAndAlgorithmMismatch()
        throws Exception
    {
        JwtService service = new JwtService(SECRET_HS512, 60_000L);

        // Plain unsigned JWT (alg=none)
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
            .subject("alice")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000L))
            .build();
        String plainToken = new PlainJWT(claims).serialize();
        assertThrows(JwtService.JwtValidationException.class, () -> service.parseTokenClaims(plainToken));

        // Valid HS256 signature with the same 64-byte secret, but service expects HS512
        SignedJWT downgraded = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        downgraded.sign(new MACSigner(SECRET_HS512.getBytes(StandardCharsets.UTF_8)));
        assertThrows(JwtService.JwtValidationException.class, () -> service.parseTokenClaims(downgraded.serialize()));
    }

    @Test
    void rejectsOversizedTokenBeforeParsing()
    {
        JwtService service = new JwtService(SECRET_HS256, 60_000L);
        String oversized = "a".repeat(JwtService.MAX_TOKEN_LENGTH + 1);
        assertThrows(JwtService.JwtValidationException.class, () -> service.parseTokenClaims(oversized));
    }

    @Test
    void resolvesBearerTokenCaseInsensitively()
    {
        JwtService service = new JwtService(SECRET_HS256, 60_000L);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer abc.def.ghi");
        assertEquals("abc.def.ghi", service.resolveToken(req));

        MockHttpServletRequest emptyReq = new MockHttpServletRequest();
        assertNull(service.resolveToken(emptyReq));
    }

    @Test
    void handlesLegacyTokenWithoutAuthoritiesOrAuthVersion()
    {
        JwtService service = new JwtService(SECRET_HS256, 60_000L);
        String token = service.createToken(Map.of(), "legacy-user");

        JwtService.TokenClaims claims = service.parseTokenClaims(token);
        assertEquals("legacy-user", claims.subject());
        assertEquals(List.of(), claims.authorities());
        assertEquals(0, service.authVersion(claims));
    }
}
