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

/**
 * Moves the {@code setting} block of the stored R2H/R2R job templates from
 * {@code job.content.setting} to {@code job.setting}. Addax reads speed limits only from
 * {@code job.setting}, so a block nested under {@code content} was silently ignored.
 *
 * <p>The templates contain bare {@code ${reader}} / {@code ${writer}} placeholders, so they are not
 * parsed as JSON here; the move works on the text and leaves formatting and placeholders intact.</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class JobTemplateSettingMigration
    implements SchemaMigrationStep
{
    private static final String VERSION = "0014";

    private static final String CHECKSUM = "java:move-job-template-setting-v1";

    private static final String JOB_KEY = "\"job\"";
    private static final String SETTING_KEY = "\"setting\"";
    private static final String CONTENT_KEY = "\"content\"";

    @Override
    public String version()
    {
        return VERSION;
    }

    @Override
    public String description()
    {
        return "move job template setting under job";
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
                String moved = moveSettingToJobLevel(row.value());
                if (moved == null || moved.equals(row.value()))
                {
                    continue;
                }
                update.setString(1, moved);
                update.setString(2, row.key());
                update.executeUpdate();
                migrated++;
            }
        }
        if (migrated > 0)
        {
            log.info("Moved setting under job for {} job template(s)", migrated);
        }
    }

    /**
     * Returns the template with {@code job.content.setting} moved to {@code job.setting}, or the
     * input unchanged when the layout is already correct or unrecognised.
     */
    static String moveSettingToJobLevel(String template)
    {
        if (template == null || template.isBlank())
        {
            return template;
        }
        int jobOpen = objectOpenAfterKey(template, 0, template.length(), JOB_KEY);
        if (jobOpen < 0)
        {
            return template;
        }
        int jobClose = matchingBrace(template, jobOpen);
        if (jobClose < 0 || objectOpenAfterKey(template, jobOpen, jobClose, SETTING_KEY) >= 0)
        {
            return template;
        }
        int contentOpen = objectOpenAfterKey(template, jobOpen, jobClose, CONTENT_KEY);
        if (contentOpen < 0)
        {
            return template;
        }
        int contentClose = matchingBrace(template, contentOpen);
        if (contentClose < 0)
        {
            return template;
        }
        int settingOpen = objectOpenAfterKey(template, contentOpen, contentClose, SETTING_KEY);
        if (settingOpen < 0)
        {
            return template;
        }
        int settingStart = keyStart(template, contentOpen, contentClose, SETTING_KEY);
        int settingClose = matchingBrace(template, settingOpen);
        if (settingStart < 0 || settingClose < 0)
        {
            return template;
        }

        // Remove the setting member and one adjacent comma so both objects stay valid.
        int removeStart = settingStart;
        int removeEnd = settingClose + 1;
        int before = settingStart - 1;
        while (before > contentOpen && Character.isWhitespace(template.charAt(before)))
        {
            before--;
        }
        if (template.charAt(before) == ',')
        {
            removeStart = before;
        }
        else
        {
            int after = settingClose + 1;
            while (after < contentClose && Character.isWhitespace(template.charAt(after)))
            {
                after++;
            }
            if (template.charAt(after) == ',')
            {
                removeEnd = after + 1;
            }
        }
        String indent = lineIndent(template, contentOpen);
        String settingText = reindent(
            template.substring(settingStart, settingClose + 1),
            lineIndent(template, settingStart),
            indent);
        return template.substring(0, jobOpen + 1)
            + "\n" + indent + settingText + ","
            + template.substring(jobOpen + 1, removeStart)
            + template.substring(removeEnd);
    }

    private static String reindent(String block, String oldIndent, String newIndent)
    {
        if (oldIndent.equals(newIndent) || !block.contains("\n"))
        {
            return block;
        }
        String[] lines = block.split("\n", -1);
        StringBuilder out = new StringBuilder(lines[0]);
        for (int i = 1; i < lines.length; i++)
        {
            String line = lines[i];
            out.append('\n');
            if (line.startsWith(oldIndent))
            {
                out.append(newIndent).append(line.substring(oldIndent.length()));
            }
            else
            {
                out.append(line);
            }
        }
        return out.toString();
    }

    private static String lineIndent(String text, int index)
    {
        int lineStart = text.lastIndexOf('\n', index - 1) + 1;
        int end = lineStart;
        while (end < index && (text.charAt(end) == ' ' || text.charAt(end) == '\t'))
        {
            end++;
        }
        return text.substring(lineStart, end);
    }

    /** Finds a top-level member key inside (open, close) and returns the index of its opening '{'. */
    private static int objectOpenAfterKey(String text, int open, int close, String quotedKey)
    {
        int keyIndex = keyStart(text, open, close, quotedKey);
        if (keyIndex < 0)
        {
            return -1;
        }
        int i = keyIndex + quotedKey.length();
        while (i < close && Character.isWhitespace(text.charAt(i)))
        {
            i++;
        }
        if (i >= close || text.charAt(i) != ':')
        {
            return -1;
        }
        i++;
        while (i < close && Character.isWhitespace(text.charAt(i)))
        {
            i++;
        }
        return i < close && text.charAt(i) == '{' ? i : -1;
    }

    /** Locates a direct member key (at nesting depth 1) inside the object opened at {@code open}. */
    private static int keyStart(String text, int open, int close, String quotedKey)
    {
        int depth = 1;
        boolean inString = false;
        for (int i = open + 1; i < close; i++)
        {
            char c = text.charAt(i);
            if (inString)
            {
                if (c == '\\')
                {
                    i++;
                }
                else if (c == '"')
                {
                    inString = false;
                }
                continue;
            }
            if (c == '"')
            {
                if (depth == 1 && text.startsWith(quotedKey, i) && isMemberKey(text, i, close, quotedKey))
                {
                    return i;
                }
                inString = true;
            }
            else if (c == '{')
            {
                depth++;
            }
            else if (c == '}')
            {
                depth--;
            }
        }
        return -1;
    }

    private static boolean isMemberKey(String text, int index, int close, String quotedKey)
    {
        int i = index + quotedKey.length();
        while (i < close && Character.isWhitespace(text.charAt(i)))
        {
            i++;
        }
        return i < close && text.charAt(i) == ':';
    }

    private static int matchingBrace(String text, int open)
    {
        int depth = 0;
        boolean inString = false;
        for (int i = open; i < text.length(); i++)
        {
            char c = text.charAt(i);
            if (inString)
            {
                if (c == '\\')
                {
                    i++;
                }
                else if (c == '"')
                {
                    inString = false;
                }
                continue;
            }
            if (c == '"')
            {
                inString = true;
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
