package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.api.ReservationTypes.CreateInput;
import cn.edu.campus.reservation.g1.application.ReservationJobs;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.reservation.g4.api.ResourceTransactionCoordinator;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Each settlement has its own transaction. Never inherit request idempotency or actor scope. */
@Component @Profile("!shell")
class DueSettlement {
    private final ReservationJobs jobs;
    private final ReservationStore store;
    private final ResourceTransactionCoordinator coordinator;
    private final System.Logger log=System.getLogger(getClass().getName());
    DueSettlement(ReservationJobs jobs,ReservationStore store,ResourceTransactionCoordinator coordinator){
        this.jobs=jobs;this.store=store;this.coordinator=coordinator;
    }
    void recheck(UUID id){
        var row=store.find(id);
        if("RESERVED".equals(row.status())&&!store.now().isBefore(row.checkinDeadline())) settle(id);
    }
    boolean beforeBooking(UUID owner,CreateInput input){
        var ids=jobs.overdue(owner,input.seatId(),input.start(),input.end());
        for(var id:ids)settle(id);
        return !ids.isEmpty();
    }
    void settle(UUID id){
        try{
            coordinator.apply(null,id,"DUE",null,null,null,UUID.randomUUID(),UUID.randomUUID());
        }catch(RuntimeException failure){
            log.log(System.Logger.Level.WARNING,"预约结算失败 "+id+" "+failure.getClass().getSimpleName());
            jobs.failed(id);
        }
    }
}
