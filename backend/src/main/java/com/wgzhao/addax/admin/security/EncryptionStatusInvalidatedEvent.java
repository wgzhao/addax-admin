package com.wgzhao.addax.admin.security;

/**
 * Application event published whenever a source, target, alert channel, or table plugin config
 * changes so {@link SecretMigrationService} invalidates its short-TTL zero-decrypt status cache
 * after transaction commit.
 */
public record EncryptionStatusInvalidatedEvent(String reason)
{
}
