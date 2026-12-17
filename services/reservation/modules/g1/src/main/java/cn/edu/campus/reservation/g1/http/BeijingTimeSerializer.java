package cn.edu.campus.reservation.g1.http;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import org.springframework.boot.jackson.JacksonComponent;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;

@JacksonComponent
public final class BeijingTimeSerializer extends ValueSerializer<Instant> {
    private static final DateTimeFormatter WIRE=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX")
        .withZone(ReservationHttp.ZONE);
    @Override public void serialize(Instant value,JsonGenerator out,SerializationContext context){
        out.writeString(WIRE.format(value));
    }
}
