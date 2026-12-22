package com.company.project.repository.cleaning;

import com.company.project.domain.bo.LastMeasuredHeight;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LastMeasuredHeightStoreTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Map<String,LastMeasuredHeight> last=new HashMap<>();
    private final Set<String> axes=Set.of("W3","W4");
    @Test void sourcesHaveSeparateStateAndAxesHaveSeparateTimestamps() throws Exception {
        var state=json.readTree("""
                {"deviceId":"other","sampledAt":101,"status":{"online":true},
                 "winches":[{"winchId":"W3","heightValid":true,"heightMeters":20}],
                 "lastMeasuredHeights":{"14":{"W3":{"meters":2.35,"observedAt":"1970-01-01T00:01:40Z"}},
                                        "15":{"W4":{"meters":22,"observedAt":"1970-01-01T00:01:40Z"}}}}
                """);
        LastMeasuredHeightStore.state(state,null,"plc-001",14,axes,last);
        assertEquals(Set.of("W3"),last.keySet());
        assertEquals("2.35",last.get("W3").meters().toString());
        var older=json.readTree("""
                {"deviceId":"plc-001","sampledAt":98,"status":{"online":false},
                 "winches":[{"winchId":"W3","heightValid":true,"heightMeters":0.7},
                            {"winchId":"W4","heightValid":true,"heightMeters":0}]}
                """);
        LastMeasuredHeightStore.state(older,Instant.ofEpochSecond(98),"plc-001",14,axes,last);
        assertEquals(Instant.ofEpochSecond(100),last.get("W3").observedAt());
        assertEquals(Instant.ofEpochSecond(98),last.get("W4").observedAt());
        assertEquals(0,last.get("W4").meters().signum());
    }
    @Test void archiveUsesValidLocalMeasurementAndItsOwnObservationTime() throws Exception {
        var winches=json.readTree("""
                [{"winchId":"W1","heightMeters":1,"heightValid":true},
                 {"winchId":"W3","heightMeters":2.5,"heightValid":true},
                 {"winchId":"W4","heightMeters":9.5,"heightValid":false}]
                """);
        var points=json.readTree("""
                [{"axis":"W1","field":"encoderCount","value":200,"valid":1},
                 {"axis":"W3","field":"encoderCount","value":100,"raw":100,"at":"100.25","valid":1},
                 {"axis":"W4","field":"encoderCount","value":0,"raw":0,"at":"100.4","valid":1}]
                """);
        LastMeasuredHeightStore.anchored(winches,points,Instant.ofEpochSecond(101),axes,last);
        assertEquals(Set.of("W3"),last.keySet());
        assertEquals(Instant.ofEpochSecond(100,250000000),last.get("W3").observedAt());
        assertEquals("2.5",last.get("W3").meters().toString());
        var invalid=json.readTree("""
                [{"axis":"W3","field":"encoderCount","value":0,"raw":0,"valid":1},
                 {"axis":"W4","field":"winchHeight","value":9.5,"valid":0}]
                """);
        LastMeasuredHeightStore.anchored(winches,invalid,Instant.ofEpochSecond(200),axes,last);
        assertEquals(Instant.ofEpochSecond(100,250000000),last.get("W3").observedAt());
        assertFalse(last.containsKey("W4"));
    }
    @Test void presenceOfHeightDictionaryPreventsFrameTimeOrAnotherAxisFromBeingUsed() throws Exception {
        var state=json.readTree("""
                {"deviceId":"plc-001","sampledAt":101,"status":{"online":true},
                 "winches":[{"winchId":"W3","heightValid":true,"heightMeters":10},
                            {"winchId":"W4","heightValid":true,"heightMeters":20}],
                 "lastMeasuredHeights":{"14":{"W3":{"meters":2.35,"observedAt":"1970-01-01T00:01:40.986Z"}}}}
                """);
        LastMeasuredHeightStore.state(state,Instant.ofEpochSecond(101),"plc-001",14,axes,last);
        assertEquals(Set.of("W3"),last.keySet());
        assertEquals(Instant.ofEpochMilli(100986),last.get("W3").observedAt());
        assertEquals("2.35",last.get("W3").meters().toString());
        for (String empty : List.of("{}", "{\"14\":{}}", "{\"15\":{}}")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode)state).set("lastMeasuredHeights",json.readTree(empty));
            last.clear();
            LastMeasuredHeightStore.state(state,Instant.ofEpochSecond(101),"plc-001",14,axes,last);
            assertTrue(last.isEmpty(),empty);
        }
    }
}
