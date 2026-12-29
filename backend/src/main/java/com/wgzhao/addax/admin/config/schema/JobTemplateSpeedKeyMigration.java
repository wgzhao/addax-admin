package com.wgzhao.addax.admin.config.schema;

import com.wgzhao.addax.admin.config.migration.SchemaMigrationStep;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Repairs the speed block of the stored R2H/R2R job templates: Addax reads
 * {@code job.setting.speed.byte}, not {@code bytes}, and ignores {@code batchSize} there
 * (a writer parameter, not a job speed knob).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class JobTemplateSpeedKeyMigration
    implements SchemaMigrationStep
{
    private static final String VERSION = "0015";

    private static final String CHECKSUM = "java:job-template-speed-keys-v1";

    private static final Pattern SPEED_HEADER = Pattern.compile("\"speed\"\\s*:\\s*\\{");

    private static final Pattern BYTES_KEY = Pattern.compile("\"bytes\"(\\s*:)");

    @Override
    public String version()
    {
        return VERSION;
    }

    @Override
    public String description()
    {
        return "fix job template speed keys";
    }

    @Override
    public String checksum()
    {
        return CHECKSUM;
    }

    @Override
    public void apply(Connection connection, Statement statement) throws SQLException
    {
        List<TemplateRow> rows = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(
            "select item_key, item_value from public.sys_item"
                + " where dict_code = 5000 and item_key in ('R2H', 'R2R')");
             ResultSet rs = select.executeQuery())
        {
            while (rs.next())
            {
                rows.add(new TemplateRow(rs.getString("item_key"), rs.getString("item_value")));
            }
        }
        int migrated = 0;
        try (PreparedStatement update = connection.prepareStatement(
            "update public.sys_item set item_value = ? where dict_code = 5000 and item_key = ?"))
        {
            for (TemplateRow row : rows)
            {
                String normalized = normalizeSpeedKeys(row.value());
                if (normalized == null || normalized.equals(row.value()))
                {
                    continue;
                }
                update.setString(1, normalized);
                update.setString(2, row.key());
                update.executeUpdate();
                migrated++;
            }
        }
        if (migrated > 0)
        {
            log.info("Normalized speed keys for {} job template(s)", migrated);
        }
    }

    static String normalizeSpeedKeys(String template)
    {
        if (template == null || template.isBlank())
        {
            return template;
        }
        Matcher matcher = SPEED_HEADER.matcher(template);
        if (!matcher.find())
        {
            return template;
        }
        int open = matcher.end() - 1;
        int close = matchingBrace(template, open);
        if (close < 0)
        {
            return template;
        }
        String body = template.substring(open + 1, close);
        String updated = BYTES_KEY.matcher(body).replaceAll("\"byte\"$1");
        updated = removeMember(updated, "\"batchSize\"");
        if (updated.equals(body))
        {
            return template;
        }
        return template.substring(0, open + 1) + updated + template.substring(close);
    }

    private static String removeMember(String body, String quotedKey)
    {
        int keyIndex = findTopLevelKey(body, quotedKey);
        if (keyIndex < 0)
        {
            return body;
        }
        int i = keyIndex + quotedKey.length();
        while (i < body.length() && Character.isWhitespace(body.charAt(i)))
        {
            i++;
        }
        if (i >= body.length() || body.charAt(i) != ':')
        {
            return body;
        }
        i++;
        while (i < body.length() && Character.isWhitespace(body.charAt(i)))
        {
            i++;
        }
        int valueEnd = skipValue(body, i);
        if (valueEnd < 0)
        {
            return body;
        }
        int removeStart = keyIndex;
        int removeEnd = valueEnd;
        int before = keyIndex - 1;
        while (before >= 0 && Character.isWhitespace(body.charAt(before)))
        {
            before--;
        }
        int after = valueEnd;
        while (after < body.length() && Character.isWhitespace(body.charAt(after)))
        {
            after++;
        }
        if (before >= 0 && body.charAt(before) == ',')
        {
            removeStart = before;
        }
        else if (after < body.length() && body.charAt(after) == ',')
        {
            removeEnd = after + 1;
            while (removeStart > 0 && Character.isWhitespace(body.charAt(removeStart - 1)))
            {
                removeStart--;
            }
        }
        return body.substring(0, removeStart) + body.substring(removeEnd);
    }

    private static int findTopLevelKey(String body, String quotedKey)
    {
        int depth = 0;
        for (int i = 0; i < body.length(); i++)
        {
            char c = body.charAt(i);
            if (c == '{' || c == '[')
            {
                depth++;
            }
            else if (c == '}' || c == ']')
            {
                depth--;
            }
            else if (c == '"')
            {
                if (depth == 0 && body.startsWith(quotedKey, i) && followedByColon(body, i + quotedKey.length()))
                {
                    return i;
                }
                int end = skipString(body, i);
                if (end < 0)
                {
                    return -1;
                }
                i = end - 1;
            }
        }
        return -1;
    }

    private static boolean followedByColon(String body, int index)
    {
        int i = index;
        while (i < body.length() && Character.isWhitespace(body.charAt(i)))
        {
            i++;
        }
        return i < body.length() && body.charAt(i) == ':';
    }

    private static int skipValue(String body, int start)
    {
        if (start >= body.length())
        {
            return -1;
        }
        char first = body.charAt(start);
        if (first == '"')
        {
            return skipString(body, start);
        }
        if (first == '{' || first == '[')
        {
            int depth = 0;
            for (int i = start; i < body.length(); i++)
            {
                char c = body.charAt(i);
                if (c == '"')
                {
                    int end = skipString(body, i);
                    if (end < 0)
                    {
                        return -1;
                    }
                    i = end - 1;
                }
                else if (c == '{' || c == '[')
                {
                    depth++;
                }
                else if (c == '}' || c == ']')
                {
                    depth--;
                    if (depth == 0)
                    {
                        return i + 1;
                    }
                }
            }
            return -1;
        }
        int end = start;
        while (end < body.length() && body.charAt(end) != ',' && body.charAt(end) != '}')
        {
            end++;
        }
        while (end > start && Character.isWhitespace(body.charAt(end - 1)))
        {
            end--;
        }
        return end;
    }

    private static int skipString(String body, int quote)
    {
        for (int i = quote + 1; i < body.length(); i++)
        {
            char c = body.charAt(i);
            if (c == '\\')
            {
                i++;
            }
            else if (c == '"')
            {
                return i + 1;
            }
        }
        return -1;
    }

    private static int matchingBrace(String text, int open)
    {
        int depth = 0;
        for (int i = open; i < text.length(); i++)
        {
            char c = text.charAt(i);
            if (c == '"')
            {
                int end = skipString(text, i);
                if (end < 0)
                {
                    return -1;
                }
                i = end - 1;
            }
            else if (c == '{')
            {
                depth++;
            }
            else if (c == '}')
            {
                depth--;
                if (depth == 0)
                {
                    return i;
                }
            }
        }
        return -1;
    }

    private record TemplateRow(String key, String value)
    {
    }
}
