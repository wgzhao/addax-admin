package com.wgzhao.addax.admin.service.source;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared target column name sanitization and deduplication for document-oriented source inspectors
 * (Elasticsearch, MongoDB) whose field paths may contain punctuation or collide case-insensitively.
 */
public final class SourceColumnNameUtil
{
    private static final int MAX_IDENTIFIER_LENGTH = 120;
    private static final Pattern NON_IDENTIFIER_CHAR = Pattern.compile("[^A-Za-z0-9_$]");

    private SourceColumnNameUtil()
    {
    }

    public static String sanitize(String rawName)
    {
        String value = NON_IDENTIFIER_CHAR.matcher(rawName.replace(".", "__")).replaceAll("_");
        if (value.isEmpty() || (!Character.isLetter(value.charAt(0)) && value.charAt(0) != '_')) {
            value = "_" + value;
        }
        return value.length() > MAX_IDENTIFIER_LENGTH ? value.substring(0, MAX_IDENTIFIER_LENGTH) : value;
    }

    public static String uniqueTargetName(String base, Set<String> used)
    {
        String candidate = base;
        int suffix = 2;
        while (!used.add(candidate.toLowerCase(Locale.ROOT))) {
            candidate = base + "_" + suffix++;
        }
        return candidate;
    }
}
