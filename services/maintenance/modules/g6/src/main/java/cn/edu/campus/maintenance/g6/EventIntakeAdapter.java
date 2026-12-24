package cn.edu.campus.maintenance.g6;

import cn.edu.campus.maintenance.g6.api.EventIntakePort;
import cn.edu.campus.maintenance.g6.api.PortFailure;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component @Profile("!shell")
class EventIntakeAdapter implements EventIntakePort {
    private final EventIntake intake;
    EventIntakeAdapter(EventIntake intake) { this.intake=intake; }
    @Override public Receipt accept(String producer, String raw) {
        try {
            var receipt=intake.accept(producer, raw);
            return new Receipt(receipt.eventId(), receipt.accepted(), receipt.duplicate());
        } catch (G6Error failure) {
            throw new PortFailure(failure.status, failure.code, failure.getMessage());
        }
    }
}
