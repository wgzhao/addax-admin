package com.wgzhao.addax.admin.service.source;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SourceColumnNameUtilTest
{
    @Test
    void sanitizesAndDeduplicatesCaseInsensitively()
    {
        assertEquals("user__first_name", SourceColumnNameUtil.sanitize("user.first-name"));
        assertEquals("_123col", SourceColumnNameUtil.sanitize("123col"));
        assertEquals("_", SourceColumnNameUtil.sanitize(""));
        assertEquals(120, SourceColumnNameUtil.sanitize("a".repeat(150)).length());

        Set<String> used = new LinkedHashSet<>();
        assertEquals("Amount", SourceColumnNameUtil.uniqueTargetName("Amount", used));
        assertEquals("amount_2", SourceColumnNameUtil.uniqueTargetName("amount", used));
        assertEquals("AMOUNT_3", SourceColumnNameUtil.uniqueTargetName("AMOUNT", used));
    }
}
