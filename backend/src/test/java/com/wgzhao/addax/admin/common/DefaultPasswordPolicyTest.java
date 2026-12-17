package com.wgzhao.addax.admin.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultPasswordPolicyTest
{
    @Test
    void detectsBuiltInSeededDefaultCredentials()
    {
        assertTrue(DefaultPasswordPolicy.isDefaultPassword("admin", "admin123"));
        assertTrue(DefaultPasswordPolicy.isDefaultPassword(" admin ", "admin123"));
        assertTrue(DefaultPasswordPolicy.isDefaultPassword("user", "user123"));
    }

    @Test
    void ignoresCustomPasswordsAndNonSeededAccounts()
    {
        assertFalse(DefaultPasswordPolicy.isDefaultPassword("admin", "StrongPass!2026"));
        assertFalse(DefaultPasswordPolicy.isDefaultPassword("user", "admin123"));
        assertFalse(DefaultPasswordPolicy.isDefaultPassword("admin", "user123"));
        assertFalse(DefaultPasswordPolicy.isDefaultPassword("operator", "admin123"));
        assertFalse(DefaultPasswordPolicy.isDefaultPassword(null, "admin123"));
        assertFalse(DefaultPasswordPolicy.isDefaultPassword("admin", null));
    }

    @Test
    void recognizesAnyBuiltInDefaultPasswordAcrossAllAccounts()
    {
        assertTrue(DefaultPasswordPolicy.isAnyDefaultPassword("admin123"));
        assertTrue(DefaultPasswordPolicy.isAnyDefaultPassword("user123"));
        assertFalse(DefaultPasswordPolicy.isAnyDefaultPassword("StrongPass!2026"));
        assertFalse(DefaultPasswordPolicy.isAnyDefaultPassword(""));
        assertFalse(DefaultPasswordPolicy.isAnyDefaultPassword(null));
    }
}
