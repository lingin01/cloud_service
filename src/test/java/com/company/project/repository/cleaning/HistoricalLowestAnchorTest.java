package com.company.project.repository.cleaning;

import com.company.project.domain.bo.plc.PlcEngineering;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.company.project.repository.cleaning.HistoricalHeightEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

class HistoricalLowestAnchorTest {
    private static final Instant AT=Instant.parse("2026-11-27T04:00:00Z");
    static final Map<Integer,BigDecimal> BOTTOM=Map.of(1,n(810518),2,n(114606),3,n(710827),4,n(716125));
    static final Map<Integer,BigDecimal> OLD=Map.of(1,n(800577),2,n(104681),3,n(701059),4,n(706367));
    static final Map<Integer,String> AXES=Map.of(1,"W1",2,"W2",3,"W3",4,"W4");
    private final Calibration before=new Calibration(9L,BigDecimal.ONE,BOTTOM,OLD,DRUM_CURVE);
    private final Calibration next=new Calibration(14L,BigDecimal.ONE,BOTTOM,CONFIRMED_LOWEST,DRUM_CURVE);

    @Test void fourVerifiedOffsetsProduceOneMetreAndBelowAnchorIsNotClamped() {
        for (int slot=1;slot<=4;slot++) {
            var raw=CONFIRMED_LOWEST.get(slot);
            var result=evaluate(scope(Rule.VERIFIED_LOWEST_100),sample(slot,raw,raw));
            assertEquals(Decision.CORRECTED_FROM_RAW,result.decision());
            assertEquals(0,BigDecimal.ONE.compareTo(result.exactCorrectedHeight()));
        }
        var raw=CONFIRMED_LOWEST.get(3).subtract(n(3000));
        var result=evaluate(scope(Rule.VERIFIED_LOWEST_100),sample(3,raw,raw));
        assertTrue(result.exactCorrectedHeight().compareTo(BigDecimal.ONE)<0);
    }

    @Test void anchoredRuleRequiresExactRawAndDoesNotUseTheOldTranslation() {
        var raw=CONFIRMED_LOWEST.get(1);
        assertEquals("MISSING_SAME_BATCH_ENCODER",evaluate(scope(Rule.VERIFIED_LOWEST_100),sample(1,raw,null)).reason());
        assertEquals("RAW_DOES_NOT_REPRODUCE_PERSISTED_HEIGHT",
                evaluate(scope(Rule.VERIFIED_LOWEST_100),sample(1,raw,raw.add(n(123)))).reason());
        assertFalse(evaluate(scope(Rule.REFERENCE_120_TO_100),sample(1,raw,raw)).corrected());
    }

    @Test void historicalOneMetreCorrectionRequiresItsOriginalAnchorHeight() {
        var published = new Calibration(15L, BigDecimal.ONE, BOTTOM, CONFIRMED_LOWEST,
                DRUM_CURVE, new BigDecimal("1.50"));
        var range = new Scope("ZQJ-01", "plc-001", AT.minusSeconds(1), AT.plusSeconds(1),
                before, published, AXES, Rule.VERIFIED_LOWEST_100);
        var raw = CONFIRMED_LOWEST.get(1);
        assertEquals("LOWEST_CALIBRATION_MISMATCH", evaluate(range, sample(1, raw, raw)).reason());
    }

    @Test void draftAddsSpeedPointsOnceToTheExistingHeightGroup() {
        var device=com.company.project.service.cleaning.HistoricalRunReplayTest.mapping();
        var original=device.collectionPolicy();
        var policy=HistoricalHeightStore.directSpeedPoints(device,original,AXES);
        var again=HistoricalHeightStore.directSpeedPoints(device,policy,AXES);
        assertEquals(policy,again);
        var speed=device.getPoints().stream().filter(p->"winchSpeed".equals(p.getField())).toList();
        assertEquals(4,speed.size());
        assertTrue(speed.stream().allMatch(p->p.getAddress()==84+p.getIndex()
                && AXES.get(p.getIndex()).equals(p.getWinchId())
                && policy.group(com.company.project.domain.bo.plc.PlcReadGroup.HEIGHT_SPEED).pointIds().contains(p.getId())));
    }

    @Test void verifiedV3FrameAcceptsJsonRoundoffAndRejectsDifferentEngineeringValues() {
        var rawHeights=List.of("2.3076968994140623","2.3069329833984376","2.284652099609375","2.256132568359375");
        var winches=java.util.stream.IntStream.range(0,rawHeights.size()).mapToObj(i->
                new TelemetrySample.WinchSample("W"+(i+1),new BigDecimal(rawHeights.get(i)),null,null,true,
                        true,null,null,false,true,false,"RUNNING","UP",0)).toList();
        var average=new BigDecimal("2.2888536376953126");
        assertDoesNotThrow(()->HistoricalHeightFrames.withCorrectedHeights(batch(winches,average)));
        assertThrows(IllegalArgumentException.class,()->HistoricalHeightFrames.withCorrectedHeights(
                batch(winches,average.add(new BigDecimal("0.000001")))));
    }

    @Test void acceptsTheObservedJdbcBoundaryWithoutMatchingAnAdjacentSampleTime() {
        var stored=Instant.parse("2026-11-27T09:00:46.068Z");
        assertTrue(HistoricalHeightPlanning.sameTime(Instant.parse("2026-11-27T09:00:46.067499600Z"),stored));
        assertFalse(HistoricalHeightPlanning.sameTime(Instant.parse("2026-11-27T09:00:46.067499400Z"),stored));
        assertFalse(HistoricalHeightPlanning.sameTime(Instant.parse("2026-11-27T09:00:46.066999600Z"),stored));
    }

    @Test void v3TotalsUseThePersistedSixDecimalDetailHeight() {
        var storedDetail=new BigDecimal("21.105000");
        var corrected=new BigDecimal("19.414999597167968");
        assertEquals("19.42",HistoricalHeightPlanning.correctedDetailTotalHeight("21.11",storedDetail,corrected));
        assertThrows(IllegalArgumentException.class,
                ()->HistoricalHeightPlanning.correctedDetailTotalHeight("21.10",storedDetail,corrected));
    }

    private static HistoricalHeightFrames.Batch batch(List<TelemetrySample.WinchSample> winches,BigDecimal average) {
        var sample=new TelemetrySample("plc-001",7,AT,List.of(),winches,null,null,average,
                new BigDecimal("0.0515643310546875"),null,average,true,0,0,null);
        var frame=new SavedFrame("batch/7",null,7,AT,Map.of(),null,sample);
        return new HistoricalHeightFrames.Batch(frame,Map.of("W3",new BigDecimal("0.616769")),
                HistoricalHeightFrames.RingHeightBasis.DERIVED,List.of(),BigDecimal.ONE);
    }

    private Scope scope(Rule rule) {return new Scope("ZQJ-01","plc-001",AT.minusSeconds(1),AT.plusSeconds(1),before,next,AXES,rule);}

    private Sample sample(int slot,BigDecimal actual,BigDecimal evidence) {
        var oldHeight=BigDecimal.ONE.add(PlcEngineering.height(actual,BOTTOM.get(slot))
                .subtract(PlcEngineering.height(OLD.get(slot),BOTTOM.get(slot))));
        return new Sample("ZQJ-01","plc-001",AXES.get(slot),slot,"test",1,AT,9L,
                oldHeight.setScale(6,RoundingMode.HALF_UP),6,evidence,Quality.ENCODER_MEASURED,null,false);
    }

    private static BigDecimal n(int value) { return BigDecimal.valueOf(value); }
}
