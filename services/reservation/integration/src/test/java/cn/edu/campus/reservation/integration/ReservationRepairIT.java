package cn.edu.campus.reservation.integration;

import cn.edu.campus.reservation.g1.api.*;
import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.*;
import cn.edu.campus.reservation.g4.api.http.RepairClaimController;
import cn.edu.campus.reservation.g4.application.MaintenanceLink;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class ReservationRepairIT extends ReservationScenario {
    private void systemCancelled(UUID id,UUID source,String old) {
        assertEquals(1,count("""
            reservation r join reservation_history h on h.reservation_id=r.id and h.version=r.version
            where r.id=? and r.source_type='REPAIR' and r.source_id=? and h.source_id=r.source_id
            and r.status='CANCELLED_SYSTEM' and h.from_status=? and h.to_status=r.status
            and r.cancel_reason='整室维修' and h.reason=r.cancel_reason and r.cancelled_at=? and h.effective_at=r.cancelled_at
            """,id,source,old,from(clock)));
        released(id,clock);
    }

    @Test void l03_01_repairBothStatusesInOneRoomOnly() {
        var a=book();
        var b=book(v,seat(room),START);
        var c=book(student(),seat(room()),START);
        at(START);
        check(u,a,"1",display(manager,room)).expect(200);
        at(START.plusSeconds(600));
        var repair=repair();
        systemCancelled(a,repair.sourceId(),"CHECKED_IN");
        systemCancelled(b,repair.sourceId(),"RESERVED");
        assertEquals(1,count("reservation where id=? and version=1 and status='RESERVED'",c));
        active(c);
        assertEquals(0,count("violation"));
    }

    private List<UUID> consecutive() {
        var results=new ArrayList<UUID>();
        for(int index=0;index<101;index++){
            var start=START.plusSeconds(3600L*index);
            var result=bookings.create(student(),new CreateInput(seat,start,start.plusSeconds(3600)),
                    new ReservationRules(4,7,15,15),7L,randomUUID(),DIGEST,randomUUID());
            assertEquals("CREATED",result.disposition());
            results.add(result.reservation().id());
        }
        return results.stream().sorted(Comparator.comparing(UUID::toString)).toList();
    }

    private void noPartialEffects() {
        assertEquals(101,count("reservation where status='RESERVED' and version=1"));
        assertEquals(101,count("resource_claim where state='ACTIVE' and source_type='PERSONAL'"));
        for(var table:List.of("reservation","resource_claim","reservation_history","claim_history","g1_outbox"))
            assertEquals(101,count(table),table);
        for(var table:List.of("violation","g4_operation","g4_outbox","claim_operation_result",
                "g1_outbox where event_type='ReservationCancelled'")) assertEquals(0,count(table),table);
    }

    private void installLastBarrier(UUID last,String action) {
        db.execute("""
                create function last_claim() returns trigger language plpgsql as $$
                begin
                  if new.source_id='%s' and new.state='RELEASED' then
                    if (select count(*) from resource_claim where state='RELEASED')<>100
                      then raise exception 'unexpected ordering'; end if;
                    %s;
                  end if;
                  return new;
                end $$
                """.formatted(last,action));
        db.execute("create trigger last_claim before update on resource_claim for each row execute function last_claim()");
    }

    @Test void l03_02_abortOnLastReleaseRollsBackBothBatches() {
        var ids=consecutive();
        at(DEADLINE);
        installLastBarrier(ids.getLast(),"""
                if (select count(*) from violation)<>1 then raise exception 'expected violation'; end if;
                raise exception 'abort after 100' using errcode='23514'
                """);
        try {
            var failure=assertThrows(DataIntegrityViolationException.class,()->sources.execute(repairCommand()));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("abort after 100"));
            noPartialEffects();
        } finally {db.execute("drop function last_claim() cascade");}
    }

    @Test void l03_03_lastReleaseBlocksVisibilityUntilBothBatchesCommit() throws Exception {
        var ids=consecutive();
        var command=repairCommand();
        installLastBarrier(ids.getLast(),"perform pg_advisory_xact_lock(hashtext(current_schema()))");
        try(var pool=Executors.newSingleThreadExecutor()) {
            var pending=tx.execute(t->{
                db.query("select pg_advisory_xact_lock(hashtext(current_schema()))",rs->{});
                var f=pool.submit(()->sources.execute(command));
                blocked(f);
                noPartialEffects();
                return f;
            });
            assertInstanceOf(ClaimOutcome.Applied.class,pending.get(15,SECONDS));
            assertEquals(ids,db.queryForList("select source_id from resource_claim where state='RELEASED' order by source_id",UUID.class));
            assertEquals(101,count("reservation where status='CANCELLED_SYSTEM' and source_id=?",command.sourceId()));
            assertEquals(101,count("claim_history where state='RELEASED'"));
            assertEquals(101,count("g1_outbox where event_type='ReservationCancelled'"));
            assertEquals(1,count("resource_claim where source_type='REPAIR' and state='ACTIVE'"));
            assertEquals(0,count("violation"));
        } finally {db.execute("drop function last_claim() cascade");}
    }

    @Test void l03_04_futureRestrictionEffectiveAtConfirmation() {
        var id=book();
        var later=START.plusSeconds(1800);
        commit(restriction(seat,later),1);
        assertEquals(1,count("reservation where id=? and status='CANCELLED_SYSTEM' and cancelled_at=?",id,from(ZERO)));
        assertEquals(1,count("resource_claim where source_type='ADMIN' and start_at=? and effective_at=?",from(later),from(ZERO)));
        released(id,ZERO);
    }

    @Test void l03_05_completedBeforeRepair() {
        var id=book();
        at(START);
        check(u,id,"1",display(manager,room)).expect(200);
        at(END);
        repair();
        assertEquals(1,count("reservation where id=? and status='COMPLETED' and source_id is null",id));
        assertEquals(0,count("violation"));
        released(id,END);
    }

    @Test void repairReasonLimitCountsUnicodeCodePointsThroughCancellation() {
        var controller=app.getBean(RepairClaimController.class);
        var id=book();
        var source=randomUUID();
        var invalid=new RepairClaimController.Command(randomUUID(),"1","SET_STATE","ACTIVE",
                room,manager.userId(),"𠮷".repeat(1001),randomUUID(),null);
        var firstSource=source;
        var failure=assertThrows(ReservationException.class,()->controller.update(firstSource,invalid,new org.springframework.mock.web.MockHttpServletRequest()));
        assertEquals(400,failure.status());
        active(id);
        assertEquals(0,count("g4_operation where operation_id=?",invalid.operationId()));
        for (int length : List.of(501,1000)) {
            var cmd=new RepairClaimController.Command(randomUUID(),"1","SET_STATE","ACTIVE",
                    room,manager.userId(),"𠮷".repeat(length),randomUUID(),null);
            var applied=controller.update(source,cmd,new org.springframework.mock.web.MockHttpServletRequest());
            assertEquals("ACTIVE",applied.data().state());
            assertEquals(cmd.reason(),applied.data().reason());
            assertEquals(length==501 ? 1 : 0,applied.data().impactCount());
            if(length==501) {
                assertEquals(1,count("""
                        reservation r join reservation_history h on h.reservation_id=r.id and h.version=r.version
                        where r.id=? and r.status='CANCELLED_SYSTEM' and r.source_type='REPAIR' and r.source_id=?
                          and r.cancel_reason=? and h.reason=r.cancel_reason and h.from_status='RESERVED'
                        """,id,source,cmd.reason()));
                released(id,clock);
            }
            source=randomUUID();
        }
    }

    @Test void firstRepairReleaseRecordsOneQueryableOperationOnReplay() {
        var controller=app.getBean(RepairClaimController.class);
        var source=randomUUID();
        var command=new RepairClaimController.Command(randomUUID(),"7","SET_STATE","RELEASED",
                room,manager.userId(),"解除维修",randomUUID(),null);
        var first=controller.update(source,command,new org.springframework.mock.web.MockHttpServletRequest());
        assertEquals("RELEASED",first.data().state());
        assertEquals("7",first.data().resultVersion());
        assertEquals(0,first.data().impactCount());
        var operation=app.getBean(ResourceOperations.class).get(command.operationId()).orElseThrow();
        assertEquals("SUCCEEDED",operation.get("status"));
        assertEquals(manager.userId(),operation.get("actorId"));
        at(ZERO.plusSeconds(60));
        assertEquals(first,controller.update(source,command,new org.springframework.mock.web.MockHttpServletRequest()));
        assertEquals(1,count("""
                g4_operation o join claim_operation_result r using(operation_id)
                join resource_claim c on c.id=o.result_ref_id
                where o.operation_id=? and o.room_id=? and o.source_type='REPAIR' and o.source_id=?
                  and o.result_ref_type='CLAIM' and o.result_ref_id=? and o.result_outcome='APPLIED'
                  and o.result_version=c.version and c.version=1 and c.source_version=7
                  and c.state='RELEASED' and o.effective_at=r.effective_at and o.request_digest=r.request_digest
                """,command.operationId(),room,source,first.data().claimId()));
        assertEquals(1,count("g4_operation"));
        assertEquals(1,count("claim_history where claim_id=? and state='RELEASED'",first.data().claimId()));
        assertEquals(1,count("g4_outbox where event_type='AuditRecorded' and operation_id=?",command.operationId()));
        assertEquals(0,count("g4_outbox where event_type<>'AuditRecorded'"));
    }

    @Test void l03_06_oldRepairDoesNotReviveAfterRelease() {
        var id=book();
        var command=repair();
        at(ZERO.plusSeconds(60));
        release(command);
        assertTrue(assertInstanceOf(ClaimOutcome.Applied.class,sources.execute(command)).replayed());
        assertEquals(1,count("reservation where id=? and status='CANCELLED_SYSTEM' and version=2",id));
        assertEquals(1,count("resource_claim where source_type='REPAIR' and state='RELEASED'"));
        assertEquals(0,count("violation"));
        released(id,ZERO);
    }

    @Test void l03_07_cancelWinsThenRepair() {
        var id=book();
        cancel(id,"1").expect(200);
        repair();
        assertEquals(1,count("reservation where id=? and status='CANCELLED_USER' and version=2",id));
        released(id,ZERO);
    }

    @Test void l03_08_repairWinsThenCancel() {
        var id=book();
        var command=repair();
        cancel(id,"2").error(409,"STATE_CONFLICT");
        systemCancelled(id,command.sourceId(),"RESERVED");
    }

    private void deadline(int offset,boolean dueFirst) {
        var id=book();
        at(DEADLINE.plusSeconds(offset));
        if (dueFirst) due(id);
        var command=repair();
        if (!dueFirst) due(id);
        if(offset<0){
            systemCancelled(id,command.sourceId(),"RESERVED");
            assertEquals(0,count("violation"));
        } else {
            assertEquals(1,count("reservation where status='CANCELLED_NO_SHOW' and id=? and source_id is null",id));
            assertEquals(1,count("violation where reservation_id=? and occurred_at=?",id,from(DEADLINE)));
            assertEquals(1,count("violation"));
            released(id,DEADLINE);
        }
        assertEquals(1,count("g1_outbox where event_type='ReservationCancelled'"));
    }
    @Test void l03_09_repairBeforeEarlyScan(){deadline(-30,false);}
    @Test void l03_10_earlyScanBeforeRepair(){deadline(-30,true);}
    @Test void l03_11_repairBeforeExactScan(){deadline(0,false);}
    @Test void l03_12_exactScanBeforeRepair(){deadline(0,true);}
    @Test void l03_13_repairBeforeLateScan(){deadline(30,false);}
    @Test void l03_14_lateScanBeforeRepair(){deadline(30,true);}

    @Test void l03_15_onlyDisabledSeatIsAffected() {
        var id=book();
        var other=book(v,seat(room),START);
        commit(restriction(seat,START),1);
        assertEquals(1,count("reservation where id=? and status='CANCELLED_SYSTEM'",id));
        assertEquals(1,count("reservation where id=? and status='RESERVED' and version=1",other));
        released(id,ZERO);
        active(other);
    }

    private ResourceChangeView.Restrict change(){return new ResourceChangeView.Restrict(seat,START,END,"停用");}
    private ResourceCaller actor(){return ResourceCaller.manager(manager,room,null);}
    private void denied(ResourceCaller caller,ResourceChangeView restriction) {
        var failure=assertThrows(ReservationException.class,()->
                app.getBean(MaintenanceLink.class).targets(room,restriction,caller));
        assertEquals(404,failure.status());
        assertEquals("NOT_FOUND",failure.code());
        assertTrue(failure.fields().isEmpty()&&failure.conflicts().isEmpty());
    }

    @Test void l06_01_managerReadsOnlyThisRoom() {
        var id=book();
        book(v,seat(room()),START);
        var page=app.getBean(ReservationQueryPort.class).maintenanceTargets(room,change(),actor(),null);
        assertNull(page.nextCursor());
        assertEquals(1,page.items().size());
        var item=page.items().getFirst();
        assertEquals(id,item.reservation().id());
        assertEquals(room,item.reservation().roomId());
        assertEquals(u.deptId(),item.departmentSnapshot());
        assertEquals(List.of(item.reservation()),app.getBean(MaintenanceLink.class).targets(room,change(),actor()));
    }

    @Test void l06_02_dueCannotReadCandidates() {
        book();
        denied(ResourceCaller.due(),change());
    }

    @Test void l06_03_repairCannotReadAnotherRoom() {
        book();
        denied(ResourceCaller.repair(room(),randomUUID(),randomUUID()),new ResourceChangeView.Restrict(null,clock,null,"维修"));
    }

    @Test void l06_04_boundRepairUsesLockTimeAndWholeRoom() {
        var id=book();
        var command=repairCommand();
        var caller=ResourceCaller.repair(room,command.sourceId(),command.operationId());
        denied(caller,new ResourceChangeView.Restrict(seat,clock,null,"维修"));
        denied(caller,new ResourceChangeView.Restrict(null,clock,END,"维修"));
        denied(caller,new ResourceChangeView.RoomUpdate(Map.of("enabled",false)));
        at(ZERO.plusSeconds(60));
        assertInstanceOf(ClaimOutcome.Applied.class,sources.execute(command));
        systemCancelled(id,command.sourceId(),"RESERVED");
        assertEquals(1,count("""
            resource_claim where source_type='REPAIR' and source_id=? and seat_id is null
            and start_at=? and effective_at=? and end_at is null
            """,command.sourceId(),from(clock),from(clock)));
    }

    @Test void l06_05_managerCursorAcross101ConsecutiveBookings() {
        var ids=consecutive();
        var restriction=new ResourceChangeView.Restrict(seat,START,START.plusSeconds(101*3600),"停用");
        var query=app.getBean(ReservationQueryPort.class);
        var first=query.maintenanceTargets(room,restriction,actor(),null);
        assertEquals(ids.subList(0,100),first.items().stream().map(t->t.reservation().id()).toList());
        assertEquals(ids.get(99),first.nextCursor());
        var last=query.maintenanceTargets(room,restriction,actor(),first.nextCursor());
        assertEquals(List.of(ids.getLast()),last.items().stream().map(t->t.reservation().id()).toList());
        assertNull(last.nextCursor());
        assertEquals(ids,app.getBean(MaintenanceLink.class).targets(room,restriction,actor()).stream().map(Reservation::id).toList());
    }
}
