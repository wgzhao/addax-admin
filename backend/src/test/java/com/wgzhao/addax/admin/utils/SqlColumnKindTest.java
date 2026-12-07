package com.wgzhao.addax.admin.utils;

import com.wgzhao.addax.admin.common.DbType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SqlColumnKindTest
{
    @Test
    void classifiesSharedAliasesAndModifiersConsistently()
    {
        assertEquals(SqlColumnKind.INTEGER, SqlColumnKind.of("INT(11) UNSIGNED"));
        assertEquals(SqlColumnKind.BIGINT, SqlColumnKind.of("largeint"));
        assertEquals(SqlColumnKind.DECIMAL, SqlColumnKind.of("decimalv3(18, 2)"));
        assertEquals(SqlColumnKind.DATE, SqlColumnKind.of("datev2"));
        assertEquals(SqlColumnKind.TIMESTAMP, SqlColumnKind.of("datetimev2(3)"));
        assertEquals(SqlColumnKind.TIMESTAMPTZ, SqlColumnKind.of("timestamp with time zone"));
        assertEquals(SqlColumnKind.STRING, SqlColumnKind.of("string"));
        assertEquals(SqlColumnKind.TEXT, SqlColumnKind.of(""));
        assertEquals(SqlColumnKind.TEXT, SqlColumnKind.of(null));
    }

    @Test
    void preservesRdbmsAndDorisRenderingSemantics()
    {
        assertEquals("varchar(255)", RdbmsDdlUtil.renderType(DbType.MYSQL, "string", 0, 0, 0));
        assertEquals("string", DorisDdlUtil.renderType("string", 0, 0, 0));
        assertEquals("varchar(255)", DorisDdlUtil.renderType("varchar", 0, 0, 0));
        assertEquals("bigint", DorisDdlUtil.renderType("int unsigned", 0, 0, 0));
        assertEquals("largeint", DorisDdlUtil.renderType("bigint unsigned", 0, 0, 0));
        assertEquals("timestamptz", RdbmsDdlUtil.renderType(DbType.POSTGRESQL, "timestamp with time zone", 0, 0, 0));
        assertEquals("datetime(3)", DorisDdlUtil.renderType("timestamp with time zone", 0, 0, 3));
        assertThrows(DorisDdlUtil.DorisDdlException.class, () -> DorisDdlUtil.renderType("blob", 0, 0, 0));
    }
}
