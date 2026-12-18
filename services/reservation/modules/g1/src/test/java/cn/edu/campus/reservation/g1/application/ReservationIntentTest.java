package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReservationIntentTest {
    @Test void L01_02(){
        var writes=new ReservationWrites(new org.springframework.jdbc.core.JdbcTemplate(){
            @Override public void query(String sql,org.springframework.jdbc.core.RowCallbackHandler cb,Object... args){
                assertTrue(sql.contains("g1_idempotency"));
            }
        },null,null,null);
        UUID actor=UUID.randomUUID(),key=UUID.randomUUID();
        var error=assertThrows(ReservationException.class,()->writes.run(actor,ReservationWrites.CREATE,key,"a".repeat(64),
            UUID.randomUUID(),201,()->writes.intent(actor,ReservationWrites.CREATE,key,"b".repeat(64))));
        assertEquals("IDEMPOTENCY_CONFLICT",error.code());
    }
}
