package com.wgzhao.addax.admin.config;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EtlTableViewTest
{
    @Test
    void reconcileSkipsDdlWhenStoredFingerprintMatches() throws Exception
    {
        Connection connection = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        Statement statement = mock(Statement.class);

        when(connection.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn(EtlTableView.FINGERPRINT);

        assertFalse(EtlTableView.reconcile(connection, statement));
        verify(statement, never()).execute(anyString());
    }

    @Test
    void reconcileRecreatesViewWhenFingerprintDiffersOrMissing() throws Exception
    {
        Connection connection = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        Statement statement = mock(Statement.class);

        when(connection.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn("addax-view:stale");

        assertTrue(EtlTableView.reconcile(connection, statement));
        InOrder order = inOrder(statement);
        order.verify(statement).execute(EtlTableView.DROP_SQL);
        order.verify(statement).execute(EtlTableView.CREATE_SQL);
        order.verify(statement).execute(EtlTableView.commentSql());
    }
}
