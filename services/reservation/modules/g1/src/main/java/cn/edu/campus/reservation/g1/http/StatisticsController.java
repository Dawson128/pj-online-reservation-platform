package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g1.application.*;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.security.CampusPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import static cn.edu.campus.reservation.g1.http.ReservationHttp.*;

import cn.edu.campus.reservation.g4.api.ResourceHistoryPort.ResourceSlice;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.*;
import java.math.*;
import java.sql.Timestamp;

@RestController @Profile("!shell")
class StatisticsController {
    private final ResourceHistoryPort history;
    private final StatisticsRoomPort directory;
    private final JdbcTemplate jdbc;
    StatisticsController(ResourceHistoryPort history,StatisticsRoomPort directory,JdbcTemplate jdbc){
        this.history=history;this.directory=directory;this.jdbc=jdbc;
    }

    record Day(LocalDate date,UUID roomId){}
    record Usage(BigDecimal numerator,BigDecimal denominator,BigDecimal rate){}
    record Row(LocalDate date,UUID roomId,int reservationCount,int checkedInCount,int activeViolationCount,
        int correctedViolationCount,int systemCancelledCount,BigDecimal numeratorSeatMinutes,
        BigDecimal denominatorSeatMinutes,BigDecimal occupancyRate,int futureReservationCount){}
    static Instant midnight(LocalDate d){return d.atStartOfDay(ZONE).toInstant();}

    static void window(LocalDate start,LocalDate end){
        if(end.isBefore(start)||end.isAfter(start.plusDays(30)))throw invalid();
    }

    @GetMapping({"/api/m1/statistics","/api/m1/statistics/rooms"})
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Object statistics(@AuthenticationPrincipal CampusPrincipal p,HttpServletRequest r){
        var q=query(r,"page","pageSize","roomId","startDate","endDate");
        LocalDate start=LocalDate.parse(text(q.get("startDate"),10)),end=LocalDate.parse(text(q.get("endDate"),10));
        window(start,end);
        var pg=page(q);
        var at=jdbc.queryForObject("select transaction_timestamp()",Timestamp.class).toInstant();
        if(r.getRequestURI().endsWith("/rooms"))return ok(r,paged(directory.list(p,start,end,room(q),pg),at));
        // A directory page counts rooms. A statistics page counts day/room pairs.
        var rooms=new ArrayList<StatisticsRoomPort.StatisticRoom>();
        for(int i=1;;i++){
            var part=directory.list(p,start,end,room(q),new PageRequest(i,100));
            rooms.addAll(part.items());
            if(rooms.size()==part.total())break;
            if(part.items().isEmpty()||rooms.size()>part.total())throw unavailable();
        }
        rooms.sort(Comparator.comparing(room->room.roomId().toString()));
        int count=0;
        var rows=new ArrayList<Row>();
        for(var date=start;!date.isAfter(end);date=date.plusDays(1)){
            Instant next=midnight(date.plusDays(1));
            for(var room:rooms){
                if(!room.registeredAt().isBefore(next))continue;
                if(count++>=pg.offset()&&rows.size()<pg.pageSize())rows.add(row(p,new Day(date,room.roomId()),at));
            }
        }
        return ok(r,Map.of("startDate",start,"endDate",end,"asOf",at,"definitionVersion",1,
            "rows",paged(new PageResult<>(rows,pg.page(),pg.pageSize(),count),at)));
    }

    private Row row(CampusPrincipal p,Day day,Instant at){
        return row(day,at,pieces(p,day,at));
    }

    private Row row(Day day,Instant at,List<BasisSlice> pieces){
        var start=midnight(day.date());var end=midnight(day.date().plusDays(1));
        var counts=jdbc.queryForMap("""
            select count(*) filter(where r.cancelled_at is null) total,
              count(*) filter(where r.checked_in_at is not null) checked,
              count(*) filter(where v.status='ACTIVE') active,count(*) filter(where v.status='CORRECTED') corrected,
              count(*) filter(where r.status='CANCELLED_SYSTEM') cancelled,
              count(*) filter(where r.cancelled_at is null and r.start_at>?) future
            from reservation r left join violation v on v.reservation_id=r.id
            where r.room_id=? and r.start_at<? and r.end_at>?
            """,Timestamp.from(at),day.roomId(),Timestamp.from(end),Timestamp.from(start));
        return row(day,counts,pieces);
    }

    private Row row(Day day,Map<String,Object> counts,List<BasisSlice> pieces){
        var usage=measure(pieces.stream().map(BasisSlice::measured).toList());
        return new Row(day.date(),day.roomId(),number(counts,"total"),number(counts,"checked"),number(counts,"active"),
            number(counts,"corrected"),number(counts,"cancelled"),usage.numerator(),usage.denominator(),usage.rate(),number(counts,"future"));
    }
    record Interval(Instant from,Instant to){}
    record BasisSlice(UUID seatId,Instant from,Instant to,boolean open,String sourceType,UUID sourceId,
                      boolean active,String version,Instant measuredFrom,Instant measuredTo,boolean checkinDeadlineApplied){
        ResourceSlice measured(){
            return new ResourceSlice(seatId,measuredFrom,measuredTo,open,sourceType,sourceId,active,Long.parseLong(version));
        }
    }

    @GetMapping("/api/m1/statistics/basis")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Object basis(@AuthenticationPrincipal CampusPrincipal p,HttpServletRequest r){
        var q=query(r,"roomId","date","page","pageSize");
        var roomId=id(q.get("roomId"));
        var date=LocalDate.parse(text(q.get("date"),10));
        var pg=page(q);
        // Even a future/empty day must pass current room-level authorization.
        var rooms=directory.list(p,date,date,roomId,PageRequest.firstPage());
        if(rooms.items().stream().noneMatch(room->room.roomId().equals(roomId)))throw missing();
        auditRoom(r,roomId);
        var at=jdbc.queryForObject("select transaction_timestamp()",Timestamp.class).toInstant();
        var day=new Day(date,roomId);
        var all=pieces(p,day,at);
        var start=midnight(date);var end=midnight(date.plusDays(1));
        var until=at.isBefore(start)?start:at.isBefore(end)?at:end;
        return ok(r,Map.of("date",date,"roomId",roomId,"asOf",at,"definitionVersion",1,
            "windowStart",start,"windowEnd",end,"measuredUntil",until,
            "openingIntervals",openingIntervals(all),"summary",row(day,at,all),
            "slices",paged(new PageResult<>(all.stream().skip(pg.offset()).limit(pg.pageSize()).toList(),
                pg.page(),pg.pageSize(),all.size()),at)));
    }

    private List<BasisSlice> pieces(CampusPrincipal p,Day day,Instant at){
        var start=midnight(day.date());var end=midnight(day.date().plusDays(1));
        var until=end.isBefore(at)?end:at;
        var pieces=new ArrayList<BasisSlice>();
        if(start.isBefore(until)){
            UUID cursor=null;
            var seen=new HashSet<UUID>();
            do{
                var part=history.slices(p,day.roomId(),start,until,cursor);
                if(part.nextCursor()!=null&&(part.items().isEmpty()||!seen.add(part.nextCursor())))throw unavailable();
                var personal=part.items().stream().filter(piece->"PERSONAL".equals(piece.sourceType()))
                    .map(ResourceSlice::sourceId).distinct().toList();
                Map<UUID,Instant> deadlines=new HashMap<>();
                if(!personal.isEmpty()){
                    var marks=String.join(",",Collections.nCopies(personal.size(),"?"));
                    jdbc.query("select id,checkin_deadline from reservation where checked_in_at is null and id in ("+marks+")",
                        (org.springframework.jdbc.core.RowCallbackHandler)rs->deadlines.put(rs.getObject(1,UUID.class),rs.getTimestamp(2).toInstant()),personal.toArray());
                }
                for(var piece:part.items()){
                    var deadline="PERSONAL".equals(piece.sourceType())?deadlines.get(piece.sourceId()):null;
                    boolean capped=deadline!=null&&deadline.isBefore(piece.to());
                    var measuredTo=capped?(deadline.isBefore(piece.from())?piece.from():deadline):piece.to();
                    pieces.add(new BasisSlice(piece.seatId(),piece.from(),piece.to(),piece.open(),piece.sourceType(),
                        piece.sourceId(),piece.active(),Long.toString(piece.version()),piece.from(),measuredTo,capped));
                }
                cursor=part.nextCursor();
            }while(cursor!=null);
        }
        pieces.sort(Comparator.comparing((BasisSlice piece)->piece.seatId().toString())
            .thenComparing(BasisSlice::from).thenComparing(BasisSlice::to)
            .thenComparing(piece->Objects.toString(piece.sourceType(),""))
            .thenComparing(piece->Objects.toString(piece.sourceId(),""))
            .thenComparingLong(piece->Long.parseLong(piece.version())));
        return List.copyOf(pieces);
    }

    // Room display only: union of seat opening intervals, before restrictions are subtracted.
    static List<Interval> openingIntervals(List<BasisSlice> pieces){
        var open=pieces.stream().filter(piece->piece.sourceType()==null&&piece.open())
            .map(piece->new Interval(piece.from(),piece.to()))
            .sorted(Comparator.comparing(Interval::from).thenComparing(Interval::to)).toList();
        var result=new ArrayList<Interval>();
        for(var interval:open){
            if(!interval.from().isBefore(interval.to()))continue;
            if(result.isEmpty()||result.getLast().to().isBefore(interval.from()))result.add(interval);
            else if(result.getLast().to().isBefore(interval.to())){
                var previous=result.removeLast();result.add(new Interval(previous.from(),interval.to()));
            }
        }
        return List.copyOf(result);
    }
    private static int number(Map<String,Object> values,String key){return Math.toIntExact(((Number)values.get(key)).longValue());}

    // Sweep per seat. Concurrent maintenance and whole-room restrictions subtract the union once.
    static Usage measure(List<ResourceSlice> pieces){
        Map<UUID,TreeMap<Instant,int[]>> seats=new HashMap<>();
        for(var piece:pieces){
            if(!piece.from().isBefore(piece.to()))continue;
            int kind=piece.sourceType()==null&&piece.open()?0:!piece.active()?-1:
                "PERSONAL".equals(piece.sourceType())?1:2;
            if(kind<0)continue;
            var points=seats.computeIfAbsent(piece.seatId(),k->new TreeMap<>());
            points.computeIfAbsent(piece.from(),k->new int[3])[kind]++;
            points.computeIfAbsent(piece.to(),k->new int[3])[kind]--;
        }
        long available=0,used=0;
        for(var points:seats.values()){
            int[] active=new int[3];
            Instant last=null;
            for(var point:points.entrySet()){
                if(last!=null&&active[0]>0&&active[2]==0){
                    long nanos=Duration.between(last,point.getKey()).toNanos();
                    available=Math.addExact(available,nanos);
                    if(active[1]>0)used=Math.addExact(used,nanos);
                }
                for(int i=0;i<3;i++)active[i]+=point.getValue()[i];
                last=point.getKey();
            }
        }
        return new Usage(divide(used,60_000_000_000L),divide(available,60_000_000_000L),available==0?null:divide(used,available));
    }
    private static BigDecimal divide(long a,long b){
        return BigDecimal.valueOf(a).divide(BigDecimal.valueOf(b),6,RoundingMode.HALF_UP);
    }
}
