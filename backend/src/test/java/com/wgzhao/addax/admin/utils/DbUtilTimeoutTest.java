package com.wgzhao.addax.admin.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DbUtilTimeoutTest
{
    @Test
    void clickhouseUsesClientV2TimeoutProperties()
    {
        String url = DbUtil.withJdbcTimeouts("jdbc:clickhouse://host:8123/default");
        assertTrue(url.contains("connection_timeout=10000"));
        assertTrue(url.contains("socket_timeout=120000"));
        assertFalse(url.contains("connect_timeout="));
    }

    @Test
    void clickhouseKeepsUserSuppliedTimeout()
    {
        String url = DbUtil.withJdbcTimeouts(
            "jdbc:clickhouse://host:8123/default?connection_timeout=3000&socket_timeout=4000");
        assertTrue(url.contains("connection_timeout=3000"));
        assertTrue(url.contains("socket_timeout=4000"));
        assertFalse(url.contains("connection_timeout=10000"));
        assertFalse(url.contains("socket_timeout=120000"));
    }
}
