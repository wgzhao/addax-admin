package com.wgzhao.addax.admin.security;

/**
 * Non-sensitive identity of the record being decrypted so runtime and CLI errors point directly
 * to a human-readable resource without leaking credential or ciphertext contents.
 */
public record SecretResourceContext(
    String resourceType,
    String resourceId,
    String resourceName
)
{
    public static SecretResourceContext of(String resourceType, Object resourceId, String resourceName)
    {
        return new SecretResourceContext(
            resourceType == null || resourceType.isBlank() ? "UNKNOWN" : resourceType,
            resourceId == null ? "unsaved" : String.valueOf(resourceId),
            resourceName == null ? "" : resourceName.trim()
        );
    }

    public String formatLabel()
    {
        String base = resourceType + "#" + resourceId;
        if (resourceName == null || resourceName.isBlank()) {
            return base;
        }
        return base + " (" + resourceName + ")";
    }
}
