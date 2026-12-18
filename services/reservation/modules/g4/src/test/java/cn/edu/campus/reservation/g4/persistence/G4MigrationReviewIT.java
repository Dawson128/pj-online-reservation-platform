package cn.edu.campus.reservation.g4.persistence;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class G4MigrationReviewIT {
 @Test void existingDeliveredEventsAndUnlinkedHistoriesUpgradeWithoutLosingFacts()throws Exception{
  String url=Objects.requireNonNull(System.getenv("G4_SCOPE_TEST_DB_URL"));
  assertTrue(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g4_scope_it_[a-z0-9_]+"));
  var ds=new DriverManagerDataSource(url,System.getenv("G4_SCOPE_TEST_DB_USERNAME"),System.getenv("G4_SCOPE_TEST_DB_PASSWORD"));
  try(var c=ds.getConnection()){
   c.setAutoCommit(false);
   var db=new JdbcTemplate(new SingleConnectionDataSource(c,true));
   try{
    String schema="g4_upgrade_"+UUID.randomUUID().toString().replace("-","");
    db.execute("create schema "+schema);db.execute("set local search_path to "+schema);
    List<Path> scripts;
    try(var files=Files.list(Path.of("../../db/m1/g4"))){scripts=files.filter(f->f.toString().endsWith(".sql")).sorted().toList();}
    for(var file:scripts)if(!file.getFileName().toString().startsWith("V20261218_"))db.execute(Files.readString(file));
    UUID room=UUID.randomUUID(),claim=UUID.randomUUID(),source=UUID.randomUUID(),operation=UUID.randomUUID(),event=UUID.randomUUID();
    db.update("insert into room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled) values (?,1,'R','R','L','A','CLASSROOM',1,true,true)",room);
    db.update("""
      insert into resource_claim(id,version,room_id,source_type,source_id,start_at,state,effective_at,reason,source_version,operation_id)
      values (?,1,?,'REPAIR',?,now(),'ACTIVE',now(),'old repair',1,?)
      """,claim,room,source,operation);
    db.update("""
      insert into claim_history(id,claim_id,event_id,state,effective_at,processed_at,reason,operation_id,source_version)
      values (gen_random_uuid(),?,gen_random_uuid(),'ACTIVE',now(),now(),'old repair',?,1)
      """,claim,operation);
    db.update("""
      insert into g4_outbox(id,event_id,event_type,schema_version,producer,aggregate_type,aggregate_id,aggregate_version,
        room_id,occurred_at,actor_kind,trace_id,operation_id,payload,attempt_count,next_retry_at,delivered_at)
      values (gen_random_uuid(),?,'ClaimInvalidated',1,'G4','WHOLE',?,1,?,now(),'SYSTEM',?,?,'{}',3,null,now())
      """,event,source,room,event,operation);
    for(var file:scripts)if(file.getFileName().toString().startsWith("V20261218_"))db.execute(Files.readString(file));
    assertEquals(1,db.queryForObject("select count(*) from g4_outbox where event_id=? and destination='G6' and delivered_at is not null and attempt_count=3",Integer.class,event));
    assertEquals(1,db.queryForObject("select count(*) from g4_outbox where event_id=? and destination='G2' and delivered_at is null and attempt_count=0",Integer.class,event));
    assertEquals(1,db.queryForObject("select count(*) from claim_history h join g4_outbox o on o.event_id=h.audit_event_id where o.event_type='AuditRecorded' and o.destination='G6'",Integer.class));
    var audit=new JsonMapper().readTree(db.queryForObject("select payload::text from g4_outbox where event_type='AuditRecorded'",String.class));
    assertEquals("CLAIM_HISTORY_RECONCILE",audit.path("audit").path("action").asString());
    assertEquals("SYSTEM",audit.path("actorKind").asString());assertTrue(audit.path("actorId").isNull());
    assertEquals(source.toString(),audit.path("aggregate").path("id").asString());
    assertEquals(1,db.queryForObject("select count(*) from resource_claim where id=? and state='ACTIVE'",Integer.class,claim));
   }finally{c.rollback();}
  }
 }
}
