package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SiteTimingTest {
    @Test void transactionCanResumeAfterTakingSiteLockAndReleaseOnlyItsOwnMarker() {
        var jdbc=mock(NamedParameterJdbcTemplate.class,RETURNS_DEEP_STUBS);
        when(jdbc.queryForObject(anyString(),any(MapSqlParameterSource.class),eq(Long.class))).thenReturn(1L);
        var db=new SchemaJdbc(jdbc,new ObjectMapper());
        var owners=(Map<?,?>)org.springframework.test.util.ReflectionTestUtils.getField(db,"localOwners");
        TransactionSynchronizationManager.initSynchronization();
        try {
            db.lockSite(1);
            db.lockSite(1);
            var callbacks=TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1,callbacks.size());
            var outer=callbacks.get(0);
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            // Spring registers the same callback again on resume. This previously overflowed the stack.
            TransactionSynchronizationManager.registerSynchronization(outer);
            assertSame(outer,owners.get(1L));
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            db.lockSite(1);
            var newer=TransactionSynchronizationManager.getSynchronizations().get(0);
            outer.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            assertSame(newer,owners.get(1L));
            newer.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertTrue(owners.isEmpty());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
