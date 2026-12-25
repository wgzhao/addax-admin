package com.wgzhao.addax.admin.service.source;

import com.wgzhao.addax.admin.service.DictService;
import com.wgzhao.addax.admin.service.JdbcConnectionManager;
import com.wgzhao.addax.admin.service.SystemConfigService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClickHouseSourceMetadataTest
{
    private static final String URL = "jdbc:clickhouse://host:8123";
    private static final SourceRef SOURCE = new SourceRef(53, "clickhouse", URL, "log_etl", "secret", null);

    @Test
    void listsClickHouseDatabasesBecauseCatalogsAreEmptyInDriverV2() throws Exception
    {
        JdbcConnectionManager connections = mock(JdbcConnectionManager.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet databases = mock(ResultSet.class);
        when(connections.open(URL, "log_etl", "secret")).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT name FROM system.databases ORDER BY name")).thenReturn(databases);
        when(databases.next()).thenReturn(true, true, false);
        when(databases.getString(1)).thenReturn("default", "logs");

        List<String> names = adapter(connections).listNamespaces(SOURCE);

        assertEquals(List.of("default", "logs"), names);
        verify(connection, never()).getMetaData();
    }

    @Test
    void passesSelectedDatabaseForBothClickHouseDriverGenerations() throws Exception
    {
        JdbcConnectionManager connections = mock(JdbcConnectionManager.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connections.open(URL, "log_etl", "secret")).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        ResultSet keys = emptyResultSet();
        ResultSet columns = emptyResultSet();
        when(metadata.getPrimaryKeys(eq("logs"), eq("logs"), eq("events"))).thenReturn(keys);
        when(metadata.getColumns(eq("logs"), eq("logs"), eq("events"), isNull())).thenReturn(columns);

        adapter(connections).inspectSchema(SOURCE, "logs", "events", SchemaMode.PREVIEW);
        adapter(connections).tableHints(SOURCE, "logs", "events");

        verify(metadata, org.mockito.Mockito.times(2))
            .getPrimaryKeys(eq("logs"), eq("logs"), eq("events"));
        verify(metadata, org.mockito.Mockito.times(2))
            .getColumns(eq("logs"), eq("logs"), eq("events"), isNull());
    }

    @Test
    void usesSelectedDatabaseForBothClickHouseDriverGenerationsOnColumnRefresh() throws Exception
    {
        JdbcConnectionManager connections = mock(JdbcConnectionManager.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connections.openWithRetry(URL, "log_etl", "secret")).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(connection.getSchema()).thenReturn("default");
        ResultSet columns = emptyResultSet();
        when(metadata.getColumns(eq("logs"), eq("logs"), eq("events"), isNull())).thenReturn(columns);

        adapter(connections).inspectSchema(SOURCE, "logs", "events", SchemaMode.COLUMN_REFRESH);

        verify(metadata).getColumns(eq("logs"), eq("logs"), eq("events"), isNull());
    }

    private static RdbmsSourceAdapter adapter(JdbcConnectionManager connections)
    {
        return new RdbmsSourceAdapter(
            mock(SystemConfigService.class),
            mock(DictService.class),
            mock(ObjectMapper.class),
            connections);
    }

    private static ResultSet emptyResultSet() throws Exception
    {
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.next()).thenReturn(false);
        when(resultSet.getString(anyString())).thenReturn(null);
        return resultSet;
    }
}
