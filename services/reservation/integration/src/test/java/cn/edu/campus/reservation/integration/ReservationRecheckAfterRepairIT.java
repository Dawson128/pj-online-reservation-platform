package cn.edu.campus.reservation.integration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A retained check-in timestamp alone must never turn a cancelled booking into a success. */
class ReservationRecheckAfterRepairIT extends ReservationFinalScenario {
    @Test
    void R02_signedThenCancelledByRepairRejectsNewCheckIn() {
        var id = book();
        at(START);
        signed(id);
        var first = detail(id).path("checkedInAt").asString("");
        assertFalse(first.isBlank());

        at(START.plusSeconds(600));
        repair();
        var cancelled = detail(id);
        assertEquals("CANCELLED_SYSTEM", cancelled.path("status").asString());
        assertEquals(first, cancelled.path("checkedInAt").asString());

        var code = display(manager, room);
        var before = effects(id);
        check(u, id, version(id), code).error(409, "STATE_CONFLICT");
        assertEquals(cancelled, detail(id));
        assertEquals(before, effects(id));
    }
}
