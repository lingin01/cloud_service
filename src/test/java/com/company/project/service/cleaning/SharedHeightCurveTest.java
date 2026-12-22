package com.company.project.service.cleaning;

import com.company.project.domain.bo.telemetry.SharedHeightSelection;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SharedHeightCurveTest {
    private SharedHeightSelection.Point point(String height,int total,long seq){
        return new SharedHeightSelection.Point(new BigDecimal(height),new BigDecimal(height),2,"S",seq,
                Instant.EPOCH.plusMillis(seq),Map.of(),BigDecimal.valueOf(total));
    }
    @Test void boundsSurviveRestartAndRetainBothRisingAndFallingPeaks() throws Exception {
        var curve=new SharedHeightCurve();
        curve.add(point("1.5",800,1));
        curve.add(point("2",1200,2));
        curve.add(point("2",300,3));
        for(int i=4;i<4100;i++) curve.add(point("2",810,i));
        assertEquals(3,curve.checkpoint().size());
        var mapper=new ObjectMapper().findAndRegisterModules();
        var restored=new SharedHeightCurve();
        for(var p:mapper.readValue(mapper.writeValueAsBytes(curve.checkpoint()),SharedHeightSelection.Point[].class))
            restored.add(p);
        restored.add(point("2.5",2100,4100));
        restored.add(point("2.5",400,4101));
        assertEquals(List.of(1L,3L,4100L),restored.selected().stream().map(SharedHeightSelection.Point::sequence).toList());
    }
}
