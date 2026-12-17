package com.wgzhao.addax.admin.common;

import java.util.Map;
import java.util.Set;

/**
 * Identifies built-in seeded default credentials that must be rotated before normal system use.
 */
public final class DefaultPasswordPolicy
{
    private static final Map<String, String> DEFAULT_PASSWORDS = Map.of(
        "admin", "admin123",
        "user", "user123"
    );

    private static final Set<String> RESERVED_DEFAULT_PASSWORDS = Set.copyOf(DEFAULT_PASSWORDS.values());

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

    /**
     * Returns true when {@code rawPassword} equals any built-in seeded default password regardless
     * of account name, preventing users from rotating into another seeded account's weak default.
     */
    public static boolean isAnyDefaultPassword(String rawPassword)
    {
        return rawPassword != null && RESERVED_DEFAULT_PASSWORDS.contains(rawPassword);
    }
}
