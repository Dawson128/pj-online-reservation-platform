package cn.edu.campus.reservation.g1.http;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class OperationScopeTest {
    @Test void explicitRoomExcludesSystemAndOtherRoomsBeforeAuthorization() {
        UUID selected = UUID.randomUUID();
        var targets = new LinkedHashSet<>(Arrays.asList(null, selected, UUID.randomUUID()));
        OperationController.restrictToRoom(targets, selected);
        assertEquals(Set.of(selected), targets);
        OperationController.restrictToRoom(targets, UUID.randomUUID());
        assertTrue(targets.isEmpty());
    }

    @Test void unfilteredScanStillChecksSystemAndRoomSeparately() {
        UUID room = UUID.randomUUID();
        var targets = new LinkedHashSet<>(Arrays.asList(null, room));
        OperationController.restrictToRoom(targets, null);
        assertEquals(Arrays.asList(null, room), new ArrayList<>(targets));
    }
}
