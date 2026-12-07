package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.utils.DbUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Opens JDBC connections for sources and targets, optionally reusing one session per endpoint for a
 * refresh round.
 *
 * <p>A day-cut refresh visits every table of a source and every target it writes to. Without a
 * round that is one TCP connect + login per table (and, for Hive/HDFS targets, a cold metastore
 * warm-up). The round is thread-scoped because a JDBC {@link Connection} is not thread-safe and the
 * refresh runs one source group per worker; {@link #beginRound()} is therefore called on the thread
 * that will use the connections, and {@link #endRound()} only closes what that thread opened.</p>
 *
 * <p>Outside a round every {@link #open} returns a fresh connection whose {@code close()} really
 * closes it, so manual refreshes, previews and connection tests keep their old lifecycle.</p>
 */
@Component
@Slf4j
public class JdbcConnectionManager
{
    /** Endpoint identity: credentials can change between rounds, but not inside one. */
    private record Endpoint(String url, String username)
    {
    }

    private final ThreadLocal<Map<Endpoint, Connection>> roundConnections = new ThreadLocal<>();

    public void beginRound()
    {
        endRound();
        roundConnections.set(new LinkedHashMap<>());
    }

    public void endRound()
    {
        Map<Endpoint, Connection> connections = roundConnections.get();
        if (connections == null) {
            return;
        }
        connections.forEach(JdbcConnectionManager::closeQuietly);
        roundConnections.remove();
    }

    /**
     * Drops a connection that failed mid-round so the next table opens a fresh session instead of
     * reusing a dead one until the round ends.
     */
    public void invalidate(String url, String username)
    {
        Map<Endpoint, Connection> connections = roundConnections.get();
        if (connections == null) {
            return;
        }
        Connection broken = connections.remove(new Endpoint(url, username));
        if (broken != null) {
            closeQuietly(new Endpoint(url, username), broken);
        }
    }

    public Connection open(String url, String username, String password) throws SQLException
    {
        Map<Endpoint, Connection> connections = roundConnections.get();
        if (connections == null) {
            return DbUtil.getConnection(url, username, password);
        }
        Endpoint endpoint = new Endpoint(url, username);
        Connection existing = connections.get(endpoint);
        if (existing != null && isUsable(existing)) {
            return nonClosing(existing);
        }
        if (existing != null) {
            connections.remove(endpoint);
            closeQuietly(endpoint, existing);
        }
        Connection fresh = DbUtil.getConnection(url, username, password);
        if (fresh == null) {
            return null;
        }
        connections.put(endpoint, fresh);
        return nonClosing(fresh);
    }

    /**
     * Same as {@link #open}, but a round miss uses the bounded retry path that the schema refresh
     * needs. A round hit is a proven-live session, so it is returned directly.
     */
    public Connection openWithRetry(String url, String username, String password) throws SQLException
    {
        Map<Endpoint, Connection> connections = roundConnections.get();
        if (connections == null) {
            return DbUtil.getConnectionWithRetry(url, username, password);
        }
        Endpoint endpoint = new Endpoint(url, username);
        Connection existing = connections.get(endpoint);
        if (existing != null && isUsable(existing)) {
            return nonClosing(existing);
        }
        if (existing != null) {
            connections.remove(endpoint);
            closeQuietly(endpoint, existing);
        }
        Connection fresh = DbUtil.getConnectionWithRetry(url, username, password);
        connections.put(endpoint, fresh);
        return nonClosing(fresh);
    }

    private static boolean isUsable(Connection connection)
    {
        try {
            return !connection.isClosed() && connection.isValid(2);
        }
        catch (SQLFeatureNotSupportedException e) {
            // The driver cannot validate; a closed socket surfaces on first use and invalidate().
            return true;
        }
        catch (SQLException e) {
            return false;
        }
    }

    private static void closeQuietly(Endpoint endpoint, Connection connection)
    {
        try {
            connection.close();
        }
        catch (SQLException e) {
            log.warn("Failed to close JDBC connection for target/source {}: {}", endpoint.url(), e.getMessage());
        }
    }

    /**
     * Call sites keep their try-with-resources shape; closing the handle must not close the shared
     * round session. Only {@link #endRound()} and {@link #invalidate} close the real connection.
     */
    private static Connection nonClosing(Connection delegate)
    {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
                if ("close".equals(method.getName())) {
                    return null;
                }
                try {
                    return method.invoke(delegate, args);
                }
                catch (InvocationTargetException e) {
                    throw e.getTargetException();
                }
            });
    }
}
