package com.company.project.controller;

import com.company.project.domain.exception.PageApiException;
import com.company.project.presentation.web.ForceDisplayQueryService;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ForceManagementConcurrencyTest {
    @Test void bothListsShareTwoSlotsAndReleaseThemAfterSuccessOrFailure() throws Exception {
        var service=mock(ForceDisplayQueryService.class);
        var controller=new ForceDataController(service,null,null);
        var entered=new CountDownLatch(2);
        var release=new CountDownLatch(1);
        when(service.managementPage(isNull(),isNull(),anyBoolean())).thenAnswer(call->{
            entered.countDown();
            assertTrue(release.await(10,TimeUnit.SECONDS));
            if(Boolean.TRUE.equals(call.getArgument(2)))throw new IllegalStateException("test query failed");
            return new ForceDisplayQueryService.ManagementPage(java.util.List.of(),0,1,12);
        });
        var pool=Executors.newFixedThreadPool(2);
        try{
            var one=pool.submit(()->controller.forceReadings(null,null));
            var two=pool.submit(()->controller.deviceForceTotals(null,null));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            var busy=assertThrows(PageApiException.class,()->controller.forceReadings(null,null));
            assertEquals(429,busy.status());
            assertEquals("FORCE_QUERY_BUSY",busy.errorCode());
            verify(service,times(2)).managementPage(isNull(),isNull(),anyBoolean());
            release.countDown();
            one.get(5,TimeUnit.SECONDS);
            assertInstanceOf(IllegalStateException.class,assertThrows(ExecutionException.class,
                    ()->two.get(5,TimeUnit.SECONDS)).getCause());
            assertDoesNotThrow(()->controller.forceReadings(null,null));
        }finally{
            release.countDown();
            pool.shutdownNow();
        }
    }
}
