package com.wgzhao.addax.admin.service.collection;

import com.wgzhao.addax.admin.model.EtlTarget;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IdentifierPolicyTest
{
    @Test
    void keyNormalizesAccordingToPolicyAndHandlesNull()
    {
        assertEquals("OrderTable", IdentifierPolicy.EXACT.key("OrderTable"));
        assertEquals("ordertable", IdentifierPolicy.INSENSITIVE.key("OrderTable"));
        assertEquals("", IdentifierPolicy.EXACT.key(null));
        assertEquals("", IdentifierPolicy.INSENSITIVE.key(null));
    }

    @Test
    void forTargetResolvesWriterTemplateAndTargetTypeFallback()
    {
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forTarget(null));

        assertEquals(IdentifierPolicy.INSENSITIVE, IdentifierPolicy.forTarget(target("RDBMS", "wH")));
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forTarget(target("HDFS", "wR")));
        assertEquals(IdentifierPolicy.INSENSITIVE, IdentifierPolicy.forTarget(target("HDFS", null)));
        assertEquals(IdentifierPolicy.INSENSITIVE, IdentifierPolicy.forTarget(target("", "")));
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forTarget(target("RDBMS", null)));
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forTarget(target("DORIS", "wD")));
    }

    @Test
    void forSourceProbesMysqlLowerCaseTableNamesAndHandlesFallback() throws Exception
    {
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forSource(null, "app"));

        Connection mysqlCaseSensitive = mockMysqlConnection(0);
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forSource(mysqlCaseSensitive, "app"));

        Connection mysqlCaseInsensitive = mockMysqlConnection(1);
        assertEquals(IdentifierPolicy.INSENSITIVE, IdentifierPolicy.forSource(mysqlCaseInsensitive, "app"));

        Connection hiveConn = mockProductConnection("Apache Hive");
        assertEquals(IdentifierPolicy.INSENSITIVE, IdentifierPolicy.forSource(hiveConn, "ods"));

        Connection pgConn = mockProductConnection("PostgreSQL");
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forSource(pgConn, "public"));

        // Any JDBC probe error fails safe to EXACT so distinct tables are never hidden.
        Connection brokenConn = mock(Connection.class);
        when(brokenConn.getMetaData()).thenThrow(new SQLException("connection closed"));
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forSource(brokenConn, "app"));
    }

    @Test
    void forSourceProbesSqlServerDatabaseCollation() throws Exception
    {
        Connection csSqlServer = mockSqlServerConnection(0);
        assertEquals(IdentifierPolicy.EXACT, IdentifierPolicy.forSource(csSqlServer, "app"));

        Connection ciSqlServer = mockSqlServerConnection(1);
        assertEquals(IdentifierPolicy.INSENSITIVE, IdentifierPolicy.forSource(ciSqlServer, "app"));
    }

    private EtlTarget target(String targetType, String writerTemplateKey)
    {
        EtlTarget t = new EtlTarget();
        t.setTargetType(targetType);
        t.setWriterTemplateKey(writerTemplateKey);
        return t;
    }

    private Connection mockProductConnection(String productName) throws Exception
    {
        Connection conn = mock(Connection.class);
        DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn(productName);
        return conn;
    }

    private Connection mockMysqlConnection(int lowerCaseTableNames) throws Exception
    {
        Connection conn = mockProductConnection("MySQL");
        Statement st = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery("SELECT @@lower_case_table_names")).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getInt(1)).thenReturn(lowerCaseTableNames);
        return conn;
    }

    private Connection mockSqlServerConnection(int caseInsensitiveFlag) throws Exception
    {
        Connection conn = mockProductConnection("Microsoft SQL Server");
        Statement st = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getInt(1)).thenReturn(caseInsensitiveFlag);
        return conn;
    }
}
