package com.wgzhao.addax.admin.common;

import java.util.Map;

/**
 * Identifies built-in seeded default credentials that must be rotated before normal system use.
 */
public final class DefaultPasswordPolicy
{
    private static final Map<String, String> DEFAULT_PASSWORDS = Map.of(
        "admin", "admin123",
        "user", "user123"
    );

    private DefaultPasswordPolicy()
    {
    }

    /**
     * Returns true when {@code rawPassword} matches the built-in seeded default password for
     * {@code username}. Accounts outside the seeded set always return false.
     */
    public static boolean isDefaultPassword(String username, String rawPassword)
    {
        if (username == null || rawPassword == null) {
            return false;
        }
        String defaultPassword = DEFAULT_PASSWORDS.get(username.trim());
        return defaultPassword != null && defaultPassword.equals(rawPassword);
    }
}
