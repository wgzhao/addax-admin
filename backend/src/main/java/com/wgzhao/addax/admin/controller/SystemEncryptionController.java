package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.security.SecretMigrationService;
import com.wgzhao.addax.admin.security.SecretMigrationService.EncryptionStatusDto;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin-only observability endpoint for credential encryption and key rotation status.
 * Strictly zero-decryption: inspects only key fingerprints, stored envelope prefixes,
 * and recursive plugin-config sensitive key counts.
 */
@RestController
@RequestMapping("/system")
@RequiredArgsConstructor
public class SystemEncryptionController
{
    private final SecretMigrationService secretMigrationService;

    @GetMapping("/encryption-status")
    public ResponseEntity<EncryptionStatusDto> encryptionStatus()
    {
        return ResponseEntity.ok(secretMigrationService.getEncryptionStatus());
    }
}
