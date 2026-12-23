import java.sql.*;
import java.util.*;

/** Test-only G4 initial data / lock fixture. Never packaged and never accepts arbitrary SQL. */
class G2ResourceFixture {
    public static void main(String[] args)throws Exception {
        String url=System.getenv("G2_FIXTURE_DATABASE");
        if(!"1".equals(System.getenv("G2_TEST_FIXTURES"))||url==null||!url.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/pj_g2_full_[a-z0-9_]+\\?currentSchema=m1"))throw new IllegalArgumentException("Only an explicit isolated G2 full-test database is allowed");
        if(args.length<2||!Set.of("SEED_SEAT","HOLD_ROOM").contains(args[0]))throw new IllegalArgumentException("Unknown fixture operation");
        UUID room=UUID.fromString(args[1]);
        try(var db=DriverManager.getConnection(url,"app_m1",System.getenv("G2_FIXTURE_PASSWORD"))){
            db.setAutoCommit(false);
            try(var lock=db.prepareStatement("select code from m1.room where id=? for update")){
                lock.setObject(1,room);try(var result=lock.executeQuery()){
                    if(!result.next()||!result.getString(1).matches("QA[a-f0-9]{8}"))throw new IllegalArgumentException("The fixture only controls its own synthetic QA room");
                }
            }
            if(args[0].equals("HOLD_ROOM")){
                int millis=Integer.parseInt(args[2]);if(millis<1000||millis>10000)throw new IllegalArgumentException("Bounded lock delay required");
                System.out.println("LOCKED");System.out.flush();Thread.sleep(millis);db.commit();System.out.println("RELEASED");
            }else{
                UUID seat=UUID.randomUUID();
                try(var insert=db.prepareStatement("insert into m1.seat(id,version,room_id,code,socket_type,enabled) values(?,1,?,?,'NONE',true)")){
                    insert.setObject(1,seat);insert.setObject(2,room);insert.setString(3,"QA"+seat.toString().replace("-",""));insert.executeUpdate();
                }
                try(var advance=db.prepareStatement("update m1.room set version=version+1,updated_at=clock_timestamp() where id=?")){advance.setObject(1,room);if(advance.executeUpdate()!=1)throw new IllegalStateException("Synthetic fixture room disappeared");}
                db.commit();System.out.println("SEAT "+seat);
            }
        }
    }
}
