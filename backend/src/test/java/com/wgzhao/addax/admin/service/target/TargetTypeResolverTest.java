package com.wgzhao.addax.admin.service.target;

import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class TargetTypeResolverTest
{
    @Test
    void resolvesWriterKeyBeforeTargetTypeAndRejectsMissingType()
    {
        TargetTypeResolver resolver = new TargetTypeResolver(mock(JdbcTemplate.class), mock(EtlTargetRepo.class));

        EtlTarget hdfs = new EtlTarget();
        hdfs.setWriterTemplateKey("wH");
        hdfs.setTargetType("MYSQL");
        assertEquals("HDFS", resolver.resolveAdapterType(hdfs));

        EtlTarget doris = new EtlTarget();
        doris.setWriterTemplateKey("wD");
        assertEquals("DORIS", resolver.resolveAdapterType(doris));

        EtlTarget pg = new EtlTarget();
        pg.setTargetType("postgresql");
        assertEquals("RDBMS", resolver.resolveAdapterType(pg));

        EtlTarget empty = new EtlTarget();
        empty.setName("broken");
        assertThrows(ApiException.class, () -> resolver.resolveAdapterType(empty));
    }
}
