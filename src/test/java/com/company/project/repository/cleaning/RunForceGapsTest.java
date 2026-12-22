package com.company.project.repository.cleaning;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class RunForceGapsTest {
    private RunForceGaps.Reading row(long id,long device,String direction,String height,String selected,boolean measured) {
        return new RunForceGaps.Reading(id,device,device,"ROPE_FORCE",direction,new BigDecimal(height),
                selected==null?null:new BigDecimal(selected),measured);
    }
    @Test void nearestEarlierMeasurementOnlyAndNeverChainOrOverwrite() {
        var rows=List.of(row(1,1,"UP","1.48","1.50",true),row(2,1,"UP","1.95",null,true),
                row(3,2,"UP","1.99",null,true),row(4,1,"UP","2.5","2.50",false),row(5,1,"UP","3.5","3.50",true));
        assertEquals(List.of(new RunForceGaps.Gap(2,new BigDecimal("2.0")),
                new RunForceGaps.Gap(2,new BigDecimal("3.0"))),RunForceGaps.plan(rows));
    }
    @Test void neverCrossDirectionOrDevice() {
        assertTrue(RunForceGaps.plan(List.of(row(1,1,"UP","1.5","1.5",true),row(2,1,"DOWN","1.7",null,true),
                row(3,2,"UP","3","3",true),row(4,1,"UP","4","4",true))).isEmpty());
    }
}
