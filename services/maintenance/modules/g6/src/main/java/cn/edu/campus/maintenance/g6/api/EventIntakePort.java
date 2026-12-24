package cn.edu.campus.maintenance.g6.api;

import java.util.UUID;

/** G6-L01. G3 delivers after its own transaction commits; this port never writes G3 tables. */
public interface EventIntakePort {
    record Receipt(UUID eventId, boolean accepted, boolean duplicate) {}
    Receipt accept(String producer, String raw);
}
