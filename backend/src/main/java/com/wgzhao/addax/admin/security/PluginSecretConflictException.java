package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.exception.ApiException;
import lombok.Getter;

import java.util.List;

/**
 * Raised when a legacy {@code reader_plugin_config} or {@code writer_plugin_config} row contains
 * a sensitive key whose value does not match the effective managed source/target credential (or
 * has no managed credential). Refusing to render avoids silent credential drift and never persists
 * a partial job template.
 */
@Getter
public class PluginSecretConflictException
    extends ApiException
{
    private final long tableId;
    private final String tableLabel;
    private final List<String> violatingPaths;

    public PluginSecretConflictException(long tableId, String tableLabel, List<String> violatingPaths)
    {
        super(400, buildMessage(tableId, tableLabel, violatingPaths));
        this.tableId = tableId;
        this.tableLabel = tableLabel;
        this.violatingPaths = List.copyOf(violatingPaths);
    }

    private static String buildMessage(long tableId, String tableLabel, List<String> violatingPaths)
    {
        String paths = String.join(", ", violatingPaths);
        String name = (tableLabel == null || tableLabel.isBlank()) ? ("tid=" + tableId) : (tableLabel + " (tid=" + tableId + ")");
        return "拒绝生成采集任务模板：采集表 " + name + " 的插件配置包含与受管凭据不一致或无对应受管凭据的敏感键 [" + paths + "]。"
            + "修复步骤：到采集源/目标端确认密码 → 移除该键 → 重新保存（仅影响该表，其他表照常调度）。";
    }
}
