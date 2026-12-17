package cn.edu.campus.reservation.g1.http;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** P15-27: the room display must not duplicate every seat or mistake restrictions for openings. */
class StatisticsBasisIntervalsTest {
    private static final Instant START=Instant.parse("2026-10-24T00:00:00Z");
    private StatisticsController.BasisSlice slice(int seat,int from,int to,String type){
        return new StatisticsController.BasisSlice(new UUID(0,seat),START.plusSeconds(from),START.plusSeconds(to),
            type==null,type,type==null?null:new UUID(1,seat),type!=null,"1",
            START.plusSeconds(from),START.plusSeconds(to),false);
    }
    private StatisticsController.Interval interval(int from,int to){
        return new StatisticsController.Interval(START.plusSeconds(from),START.plusSeconds(to));
    }
    @Test void p15_27_openingsUnionAcrossSeatsKeepsLunchGapAndIgnoresRestrictions(){
        var result=StatisticsController.openingIntervals(List.of(
            slice(2,600,1200,null),slice(1,0,600,null),slice(2,0,600,null),
            slice(1,1800,2400,null),slice(2,1900,2100,null),
            slice(1,0,2400,"REPAIR"),slice(2,0,2400,"WHOLE")));
        assertEquals(List.of(interval(0,1200),interval(1800,2400)),result);
    }
    @Test void p15_27_closedDayHasNoOpeningIntervals(){
        assertEquals(List.of(),StatisticsController.openingIntervals(List.of(slice(1,0,1200,"ADMIN"))));
        assertEquals(List.of(),StatisticsController.openingIntervals(List.of()));
    }
}
