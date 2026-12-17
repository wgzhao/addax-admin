package com.wgzhao.addax.admin.utils;

import com.wgzhao.addax.admin.common.DbType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RdbmsDdlUtilTest
{
    @Test
    void quoteIdentAndTableRefRespectDialectSpecificDelimitersAndEscaping()
    {
        assertNull(RdbmsDdlUtil.quoteIdent(DbType.MYSQL, null));
        assertEquals("`a``b`", RdbmsDdlUtil.quoteIdent(DbType.MYSQL, "a`b"));
        assertEquals("[a]]b]", RdbmsDdlUtil.quoteIdent(DbType.SQLSERVER, "a]b"));
        assertEquals("\"a\"\"b\"", RdbmsDdlUtil.quoteIdent(DbType.POSTGRESQL, "a\"b"));
        assertEquals("\"a\"\"b\"", RdbmsDdlUtil.quoteIdent(DbType.ORACLE, "a\"b"));

        // PostgreSQL omits database qualifier; SQL Server inserts [dbo] schema; MySQL uses db.table.
        assertEquals("\"orders\"", RdbmsDdlUtil.tableRef(DbType.POSTGRESQL, "ods", "orders"));
        assertEquals("[ods].[dbo].[orders]", RdbmsDdlUtil.tableRef(DbType.SQLSERVER, "ods", "orders"));
        assertEquals("`ods`.`orders`", RdbmsDdlUtil.tableRef(DbType.MYSQL, "ods", "orders"));
        assertEquals("`orders`", RdbmsDdlUtil.tableRef(DbType.MYSQL, "  ", "orders"));
    }

    @Test
    void jsonEscapeHandlesQuotesBackslashesAndControlCharacters()
    {
        assertNull(RdbmsDdlUtil.jsonEscape(null));
        assertEquals("\\\"tbl\\\"\\\\path\\nline\\r\\t", RdbmsDdlUtil.jsonEscape("\"tbl\"\\path\nline\r\t"));
    }

    @Test
    void createTableIfNotExistsInheritsMysqlCharsetAndEscapesComments()
    {
        List<String> cols = List.of(
            RdbmsDdlUtil.columnDefinition(DbType.MYSQL, "id", "bigint", true, "pk's id"),
            RdbmsDdlUtil.columnDefinition(DbType.MYSQL, "name", "varchar(64)", false, null)
        );
        String mysqlDdl = RdbmsDdlUtil.createTableIfNotExists(
            DbType.MYSQL, "`ods`.`orders`", cols, List.of("id"), "O'Reilly's\norders");

        assertTrue(mysqlDdl.startsWith("CREATE TABLE IF NOT EXISTS `ods`.`orders`"));
        assertTrue(mysqlDdl.contains("PRIMARY KEY (`id`)"));
        assertTrue(mysqlDdl.contains("ENGINE=InnoDB"));
        // MySQL tables deliberately inherit target database charset and collation (ADR-0016).
        assertFalse(mysqlDdl.contains("CHARSET"));
        assertFalse(mysqlDdl.contains("COLLATE"));
        assertTrue(mysqlDdl.contains("COMMENT 'pk''s id'"));
        assertTrue(mysqlDdl.contains("COMMENT='O''Reilly''s orders'"));

        String sqlServerDdl = RdbmsDdlUtil.createTableIfNotExists(
            DbType.SQLSERVER, "[ods].[dbo].[orders]", List.of("[id] bigint NOT NULL"), List.of("id"), "ignored");
        assertTrue(sqlServerDdl.startsWith("IF OBJECT_ID('[ods].[dbo].[orders]', 'U') IS NULL CREATE TABLE"));
    }

    @Test
    void createDatabaseIfNotExistsSupportsOnlyMysql()
    {
        assertEquals("CREATE DATABASE IF NOT EXISTS `ods` DEFAULT CHARACTER SET utf8mb4",
            RdbmsDdlUtil.createDatabaseIfNotExists(DbType.MYSQL, "ods"));
        assertThrows(IllegalArgumentException.class,
            () -> RdbmsDdlUtil.createDatabaseIfNotExists(DbType.POSTGRESQL, "ods"));
    }

    @Test
    void modifyColumnAndSafeDefaultPreserveMysqlAttributesAndDropUnsafeExpressions()
    {
        String mysqlModify = RdbmsDdlUtil.modifyColumn(
            DbType.MYSQL, "`ods`.`t`", "id", "bigint", "user's id", true, "0", true);
        assertEquals(
            "ALTER TABLE `ods`.`t` MODIFY COLUMN `id` bigint NOT NULL DEFAULT 0 AUTO_INCREMENT COMMENT 'user''s id'",
            mysqlModify
        );

        String pgModify = RdbmsDdlUtil.modifyColumn(
            DbType.POSTGRESQL, "\"t\"", "amt", "numeric(18,2)", "ignored", true, "0", false);
        assertEquals("ALTER TABLE \"t\" ALTER COLUMN \"amt\" TYPE numeric(18,2)", pgModify);

        String mssqlModify = RdbmsDdlUtil.modifyColumn(
            DbType.SQLSERVER, "[ods].[dbo].[t]", "name", "nvarchar(200)", null, false, "'x'", false);
        assertEquals("ALTER TABLE [ods].[dbo].[t] ALTER COLUMN [name] nvarchar(200) NULL", mssqlModify);

        // Literal "NULL" reported by MySQL JDBC drivers must not be treated as a real default.
        assertFalse(RdbmsDdlUtil.hasDefault(null));
        assertFalse(RdbmsDdlUtil.hasDefault("  "));
        assertFalse(RdbmsDdlUtil.hasDefault("NULL"));
        assertTrue(RdbmsDdlUtil.hasDefault("0"));

        assertEquals("42.5", RdbmsDdlUtil.safeDefault("42.5"));
        assertEquals("'abc'", RdbmsDdlUtil.safeDefault("'abc'"));
        assertEquals("CURRENT_TIMESTAMP", RdbmsDdlUtil.safeDefault("CURRENT_TIMESTAMP"));
        assertEquals("now()", RdbmsDdlUtil.safeDefault("now()"));
        assertNull(RdbmsDdlUtil.safeDefault("NULL"));
        assertNull(RdbmsDdlUtil.safeDefault("uuid_generate_v4()"));
    }

    @Test
    void isWideningAllowsStrictCapacityGrowthAndRejectsNarrowingOrUnsafeCrossRank()
    {
        // Strings
        assertTrue(RdbmsDdlUtil.isWidening("varchar", 50, 0, "varchar(100)"));
        assertFalse(RdbmsDdlUtil.isWidening("varchar", 100, 0, "varchar(50)"));
        assertFalse(RdbmsDdlUtil.isWidening("varchar", 100, 0, "varchar(100)"));

        // Integers and floats within their own rank orders
        assertTrue(RdbmsDdlUtil.isWidening("int", 10, 0, "bigint"));
        assertTrue(RdbmsDdlUtil.isWidening("tinyint", 3, 0, "smallint"));
        assertFalse(RdbmsDdlUtil.isWidening("bigint", 19, 0, "int"));
        assertTrue(RdbmsDdlUtil.isWidening("float", 0, 0, "double"));
        assertFalse(RdbmsDdlUtil.isWidening("double", 0, 0, "float"));

        // Integer -> float/double must never count as widening because double loses precision on bigint.
        assertFalse(RdbmsDdlUtil.isWidening("bigint", 19, 0, "double"));
        assertFalse(RdbmsDdlUtil.isWidening("int", 10, 0, "float"));

        // Decimals
        assertTrue(RdbmsDdlUtil.isWidening("decimal", 10, 2, "decimal(12,2)"));
        assertTrue(RdbmsDdlUtil.isWidening("decimal", 10, 2, "decimal(10,4)"));
        assertFalse(RdbmsDdlUtil.isWidening("decimal", 12, 4, "decimal(10,2)"));

        // Cross-family never widens
        assertFalse(RdbmsDdlUtil.isWidening("int", 10, 0, "varchar(255)"));
    }

    @Test
    void renderTypeMapsBoundaryLengthsEnumsAndDialectSpecificTypes()
    {
        // String overflow bounds per dialect
        assertEquals("varchar(16383)", RdbmsDdlUtil.renderType(DbType.MYSQL, "varchar", 16383, 0, 0));
        assertEquals("text", RdbmsDdlUtil.renderType(DbType.MYSQL, "varchar", 16384, 0, 0));
        assertEquals("varchar2(4000)", RdbmsDdlUtil.renderType(DbType.ORACLE, "varchar", 4000, 0, 0));
        assertEquals("clob", RdbmsDdlUtil.renderType(DbType.ORACLE, "varchar", 4001, 0, 0));
        assertEquals("nvarchar(4000)", RdbmsDdlUtil.renderType(DbType.SQLSERVER, "varchar", 4000, 0, 0));
        assertEquals("nvarchar(max)", RdbmsDdlUtil.renderType(DbType.SQLSERVER, "varchar", 4001, 0, 0));

        // ENUM/SET degrades to at least 255 characters
        assertEquals("varchar(255)", RdbmsDdlUtil.renderType(DbType.POSTGRESQL, "enum('A','B')", 10, 0, 0));

        // Signed TINYINT widens to SMALLINT on PostgreSQL and SQL Server (where TINYINT is 0..255).
        assertEquals("smallint", RdbmsDdlUtil.renderType(DbType.SQLSERVER, "tinyint", 0, 0, 0));
        assertEquals("smallint", RdbmsDdlUtil.renderType(DbType.POSTGRESQL, "tinyint", 0, 0, 0));
        assertEquals("tinyint", RdbmsDdlUtil.renderType(DbType.MYSQL, "tinyint", 0, 0, 0));

        // Booleans, JSON, binary, timestamps
        assertEquals("tinyint(1)", RdbmsDdlUtil.renderType(DbType.MYSQL, "boolean", 0, 0, 0));
        assertEquals("bit", RdbmsDdlUtil.renderType(DbType.SQLSERVER, "boolean", 0, 0, 0));
        assertEquals("jsonb", RdbmsDdlUtil.renderType(DbType.POSTGRESQL, "json", 0, 0, 0));
        assertEquals("bytea", RdbmsDdlUtil.renderType(DbType.POSTGRESQL, "blob", 0, 0, 0));
        assertEquals("datetimeoffset", RdbmsDdlUtil.renderType(DbType.SQLSERVER, "timestamptz", 0, 0, 0));
        assertEquals("numeric(10,10)", RdbmsDdlUtil.renderType(DbType.POSTGRESQL, "decimal", 0, 10, 15));
    }
}
