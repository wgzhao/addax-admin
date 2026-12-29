package com.wgzhao.addax.admin.service.target;

import com.wgzhao.addax.admin.common.DbType;
import com.wgzhao.addax.admin.exception.ApiException;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * addax writer plugin mapping for RDBMS targets.
 *
 * Phase 1 only claims the dialects that have both a writer plugin and dialect-correct DDL/type mapping.
 * Everything else fails explicitly instead of emitting a job that references a plugin or DDL syntax we
 * never implemented.
 */
@Component
public class RdbmsWriterPlugins
{
    private static final Map<DbType, String> PLUGIN_BY_DIALECT;

    static
    {
        Map<DbType, String> map = new LinkedHashMap<>();
        map.put(DbType.MYSQL, "mysqlwriter");
        map.put(DbType.POSTGRESQL, "postgresqlwriter");
        map.put(DbType.SQLSERVER, "sqlserverwriter");
        PLUGIN_BY_DIALECT = Collections.unmodifiableMap(map);
    }

    public boolean isSupported(DbType dialect)
    {
        return dialect != null && PLUGIN_BY_DIALECT.containsKey(dialect);
    }

    public Set<DbType> supportedDialects()
    {
        return PLUGIN_BY_DIALECT.keySet();
    }

    public String supportedDialectsText()
    {
        return PLUGIN_BY_DIALECT.keySet().stream().map(Enum::name).collect(Collectors.joining(", "));
    }

    public String pluginName(DbType dialect)
    {
        String plugin = dialect == null ? null : PLUGIN_BY_DIALECT.get(dialect);
        if (plugin == null)
        {
            throw new ApiException(400, "Unsupported RDBMS target dialect '" + dialect
                + "'; supported dialects: " + supportedDialectsText());
        }
        return plugin;
    }
}
