package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.domain.Reservation;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.reservation.g4.api.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static cn.edu.campus.reservation.g1.http.StatisticsController.*;

class ReservationRulesTest {
    private final UUID seat=UUID.randomUUID(),other=UUID.randomUUID();
    private final Instant start=Instant.parse("2026-10-24T01:00:00Z");
    private ResourceHistoryPort.ResourceSlice segment(UUID id,int from,int to,String type){
        return new ResourceHistoryPort.ResourceSlice(id,start.plusSeconds(from),start.plusSeconds(to),type==null,type,
            type==null?null:UUID.randomUUID(),type!=null,1);
    }
    private void verify(String used,String available,String rate,ResourceHistoryPort.ResourceSlice... parts){
        Usage actual=measure(List.of(parts));
        assertEquals(0,new BigDecimal(used).compareTo(actual.numerator()));
        assertEquals(0,new BigDecimal(available).compareTo(actual.denominator()));
        if(rate==null)assertNull(actual.rate());else assertEquals(0,new BigDecimal(rate).compareTo(actual.rate()));
    }
    @Test void auditUsesRegisteredOperationAtBothDenialStages(){
        var id=UUID.randomUUID();
        assertEquals("G1-P13",ReservationErrors.operation(new org.springframework.mock.web.MockHttpServletRequest(
                "POST","/api/m1/admin/appeals/"+id+"/decision")));
        assertEquals("G1-P08",ReservationErrors.operation(new org.springframework.mock.web.MockHttpServletRequest(
                "GET","/api/m1/rooms/"+id+"/display-code")));
        assertEquals("G1-P06",ReservationErrors.operation(new org.springframework.mock.web.MockHttpServletRequest(
                "POST","/api/m1/reservations/"+id+"/cancel")));
    }
    @Test void P15_01(){verify("60","120","0.5",segment(seat,0,3600,null),segment(other,0,3600,null),segment(seat,0,3600,"PERSONAL"));}
    @Test void P15_02(){verify("30","30","1",segment(seat,0,3600,null),segment(seat,0,1800,"PERSONAL"),segment(seat,1800,3600,"REPAIR"));}
    @Test void P15_03(){verify("0","0",null,segment(seat,0,3600,"ADMIN"));}
    @Test void P15_04(){verify("0","60","0",segment(seat,0,3600,null));}
    @Test void P15_05(){verify("0","30","0",segment(seat,0,3600,null),segment(seat,0,1200,"ADMIN"),segment(seat,600,1800,"REPAIR"));}
    @Test void P15_06(){verify("0.5","60","0.008333",segment(seat,0,3600,null),segment(seat,0,30,"PERSONAL"));}
    @Test void P15_07(){verify("0","0",null);}
    @Test void P15_08(){verify("30","30","1",segment(seat,0,1800,null),segment(seat,0,1800,"PERSONAL"));}
    @Test void P15_overlap(){verify("0","0",null,segment(seat,0,3600,null),segment(seat,0,3600,"WHOLE"),segment(seat,30,1200,"REPAIR"));}
    private LocalDate date(int delta){return LocalDate.of(2026,10,1).plusDays(delta);}
    @Test void P15_19_P17_11(){assertDoesNotThrow(()->window(date(0),date(30)));}
    @Test void P15_20_P17_12(){assertEquals(400,assertThrows(ReservationException.class,()->window(date(0),date(31))).status());}
    @Test void P13_01(){assertEquals(new ReviewController.Resolution("KEPT",false),ReviewController.resolve("ACTIVE","PENDING","KEEP",true));}
    @Test void P13_02(){assertEquals(new ReviewController.Resolution("CORRECTED",true),ReviewController.resolve("ACTIVE","PENDING","CORRECT",true));}
    @Test void P14_01(){assertEquals(new ReviewController.Resolution("CORRECTED",true),ReviewController.resolve("ACTIVE","PENDING","CORRECT",false));}
    @Test void P13_terminal(){assertEquals(409,assertThrows(ReservationException.class,()->ReviewController.resolve("ACTIVE","KEPT","CORRECT",true)).status());}

    private Reservation reservation(Instant created){
        return Reservation.create(other,seat,start,start.plusSeconds(3600),created,new Reservation.Rules(1,4,7),List.of());
    }
    @Test void E01_02(){assertFalse(reservation(start.minusMillis(899999)).eligible(Reservation.Reminder.EARLY,start.minusSeconds(800)));}
    @Test void E02_02(){
        var checked=reservation(start.minusSeconds(1200)).checkIn(start,new Reservation.CodeMatch(seat,date(23),true));
        assertEquals(Reservation.Status.CHECKED_IN,checked.transition().next().status());
        assertFalse(checked.transition().next().eligible(Reservation.Reminder.LATE,start.plusSeconds(600)));
    }
    @Test void E02_03(){assertFalse(reservation(start.minusSeconds(1200)).cancel(start.minusSeconds(2)).next().eligible(Reservation.Reminder.LATE,start.plusSeconds(600)));}
    @Test void E02_04(){assertFalse(reservation(start.minusSeconds(1200)).eligible(Reservation.Reminder.LATE,start.plusSeconds(900)));}
    @Test void maintenanceConfirmationAndPlannedOverlapAreDistinct(){
        var deadline=start.plusSeconds(900);
        var end=start.plusSeconds(3600);
        assertTrue(new ResourceFactsPort.MaintenanceEvidence("ADMIN",seat,start.plusSeconds(300),null,
            start.plusSeconds(1800),end).affected(start.minusSeconds(60),start,end,deadline));
        assertFalse(new ResourceFactsPort.MaintenanceEvidence("ADMIN",seat,start.plusSeconds(300),null,
            end,end.plusSeconds(3600)).affected(start.minusSeconds(60),start,end,deadline));
        assertFalse(new ResourceFactsPort.MaintenanceEvidence("ADMIN",seat,start.minusSeconds(300),start,
            start,end).affected(start.minusSeconds(60),start,end,deadline));
        assertTrue(new ResourceFactsPort.MaintenanceEvidence("ADMIN",seat,start.plusSeconds(300),start.plusSeconds(1200),
            start.plusSeconds(1800),end).affected(start.minusSeconds(60),start,end,deadline));
        assertFalse(new ResourceFactsPort.MaintenanceEvidence("ADMIN",seat,deadline,null,
            start,end).affected(start.minusSeconds(60),start,end,deadline));
    }
    @Test void P01_minuteContract(){
        var weekly=new cn.edu.campus.reservation.g4.api.http.HttpViews.WeeklyView(1,0,1440);
        assertEquals("00:00",weekly.start());assertEquals("24:00",weekly.end());
        var special=new cn.edu.campus.reservation.g4.api.http.HttpViews.SegmentView(485,1200);
        assertEquals("08:05",special.start());assertEquals("20:00",special.end());
    }
    @Test void P02_01(){
        var q=AvailabilityQuery.fromStrings(PageRequest.firstPage(),start,start.plusSeconds(3600),seat,"12","东区",List.of("FIXED","RAIL"));
        assertTrue(q.availableOnly());assertEquals("12",q.seatCode());assertEquals("东区",q.area());
        assertEquals(List.of("FIXED","RAIL"),q.socketTypes().stream().map(Enum::name).toList());
    }
    private void rejected(int count,String kind,int status){
        var mapper=new JsonMapper();
        var linked=Map.of("kind","RESERVATION","id",seat);
        var data=mapper.valueToTree(Collections.nCopies(count,count==1?Map.of("kind",kind,"id",other):linked));
        var v=new RecordQueries.Violation(other,"1",start,start,seat,other,seat,start,start,"ACTIVE","未签到",null,null);
        var store=new ReservationStore(null){
            @Override public cn.edu.campus.reservation.g1.api.ReservationTypes.Reservation find(UUID id){
                return new cn.edu.campus.reservation.g1.api.ReservationTypes.Reservation(id,1,start,start,other,seat,"R","教室",seat,"01",
                    start,start.plusSeconds(3600),"CANCELLED_NO_SHOW",start.plusSeconds(900),null,start.plusSeconds(900),"未签到",
                    null,1,null,other,List.of());
            }
        };
        var handler=new ReviewController(null,null,store,null,null,null,null,mapper);
        for(var action:List.of("violation:review","violation:correct")){
            var reviewer=new cn.edu.campus.security.CampusPrincipal(other,"审核",seat,"1","1",
                List.of(new cn.edu.campus.security.CampusPrincipal.Grant(action,Map.of("kind","SYSTEM"))),false,start.plusSeconds(900).toString());
            assertEquals(List.of(new ReviewController.Evidence("RESERVATION",seat)),
                handler.evidence(mapper.valueToTree(Collections.nCopies(20,linked)),v,reviewer,action));
            assertEquals(status,assertThrows(ReservationException.class,()->handler.evidence(data,v,reviewer,action)).status());
        }
    }
    @Test void P13_18_P14_17(){rejected(0,"RESERVATION",400);}
    @Test void P13_19_P14_18(){rejected(21,"RESERVATION",400);}
    @Test void P13_20_P14_19(){rejected(1,"RESERVATION",400);}
    @Test void P13_21_P14_20(){rejected(1,"WORK_ORDER",403);}
}
