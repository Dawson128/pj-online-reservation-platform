package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.reservation.g1.application.*;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import cn.edu.campus.reservation.g4.api.*;
import java.time.*;
import java.util.UUID;
import org.springframework.scheduling.annotation.*;
import org.springframework.context.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Configuration @EnableScheduling @Profile("!shell")
@ConditionalOnProperty(name="G1_JOBS_ENABLED",matchIfMissing=true)
class ReservationScheduler {
    private final ReservationJobs jobs;
    private final DueSettlement settlement;
    private final ResourceFactsPort facts;
    private final RoomCodes codes;
    private final ReservationStore store;
    private final OutboxDelivery delivery;
    private final IdentityGateway identity;
    private Instant nextScan=Instant.MIN;
    private LocalDate rotated;
    private final System.Logger log=System.getLogger(getClass().getName());

    ReservationScheduler(ReservationJobs jobs,DueSettlement settlement,ResourceFactsPort facts,
            RoomCodes codes,ReservationStore store,OutboxDelivery delivery,IdentityGateway identity){
        this.jobs=jobs;this.settlement=settlement;this.facts=facts;this.codes=codes;this.store=store;
        this.delivery=delivery;this.identity=identity;
    }

    @Scheduled(fixedDelay=1000)
    void scan(){
        var now=store.now();
        if(now.isBefore(nextScan))return;
        int seconds=10;
        try{seconds=identity.rules().scanIntervalSeconds();}
        catch(RuntimeException ex){log.log(System.Logger.Level.WARNING,"无法读取扫描间隔，使用十秒继续到期处理");}
        nextScan=now.plusSeconds(Math.min(30,seconds));
        jobs.reconcile();
        long stop=System.nanoTime()+Duration.ofSeconds(10).toNanos();
        boolean scanReminders=true;
        while(System.nanoTime()<stop){
            int reminders=0;
            if(scanReminders){
                try{reminders=jobs.remind(100);}
                catch(RuntimeException failure){
                    scanReminders=false;
                    log.log(System.Logger.Level.ERROR,"提醒扫描失败，继续处理到期预约 "+failure.getClass().getSimpleName());
                }
            }
            var due=jobs.due(100);
            for(UUID id:due){
                if(System.nanoTime()>=stop)break;
                settlement.settle(id);
            }
            if(due.size()<100&&reminders<100&&System.nanoTime()<stop)return;
        }
        log.log(System.Logger.Level.ERROR,"结算积压超出十秒扫描预算，下一秒续扫");
        nextScan=Instant.MIN;
    }

    @Scheduled(fixedDelay=2000)
    void send(){delivery.deliver(100);}

    @Scheduled(cron="0 0 0 * * *", zone="Asia/Shanghai")
    @Scheduled(fixedDelay=15000)
    synchronized void rotate(){
        var today=store.now().atZone(ReservationHttp.ZONE).toLocalDate();
        if(today.equals(rotated))return;
        for(var room:facts.roomIds(null,null,true))codes.rotate(room);
        rotated=today;
    }
}
