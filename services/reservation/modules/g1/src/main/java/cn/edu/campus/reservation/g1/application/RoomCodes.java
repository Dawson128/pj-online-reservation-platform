package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import cn.edu.campus.reservation.g1.api.ReservationTypes.Ref;
import cn.edu.campus.reservation.g1.domain.Reservation.CodeMatch;
import cn.edu.campus.reservation.g1.persistence.ReservationStore;
import com.fasterxml.jackson.annotation.JsonFormat;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.*;
import java.time.*;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.sql.Timestamp.from;
import static java.util.UUID.randomUUID;

@Component
@Profile("!shell")
public class RoomCodes {
    private static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final ReservationStore store;
    private final ReservationEvents events;
    private final ReservationSecrets secrets;

    public record DisplayCode(UUID roomId, LocalDate date, String code, Instant validFrom, Instant validUntil,
                              @JsonFormat(shape=JsonFormat.Shape.STRING) long version) {
        @Override public String toString() { return "DisplayCode[redacted]"; }
    }
    private record Stored(String hash, byte[] cipher, long version) {}

    RoomCodes(JdbcTemplate jdbc, ReservationStore store, ReservationEvents events, ReservationSecrets secrets) {
        this.jdbc=jdbc;
        this.store=store;
        this.events=events;
        this.secrets=secrets;
    }

    @Transactional
    public DisplayCode display(UUID roomId) {
        LocalDate date=store.now().atZone(ZONE).toLocalDate();
        Stored stored=ensure(roomId,date);
        String code=new String(crypt(false,roomId,date,stored.cipher),UTF_8);
        return new DisplayCode(roomId,date,code,date.atStartOfDay(ZONE).toInstant(),
                date.plusDays(1).atStartOfDay(ZONE).toInstant(),stored.version);
    }

    @Transactional
    public void rotate(UUID roomId) { ensure(roomId,store.now().atZone(ZONE).toLocalDate()); }

    private Stored ensure(UUID room, LocalDate date) {
        for (int attempt=0; attempt<10; attempt++) {
            var row = jdbc.query("select * from room_code where room_id=? and local_date=?",
                    (rs,i) -> new Stored(rs.getString("code_hash"), rs.getBytes("encrypted_code"), rs.getLong("version")),
                    room,date);
            if (!row.isEmpty()) return row.getFirst();
            // Serialize only missing-code generation across midnight. A pending request for
            // yesterday may commit after today's rotation, so check both adjacent dates.
            if (attempt==0) jdbc.query("select pg_advisory_xact_lock(hashtextextended(?,0))",
                    rs -> {}, "G1:room-code:"+room);
            byte[] value=new byte[8];
            for (int i=0; i<8; i++) value[i]=(byte) ALPHABET.charAt(random.nextInt(ALPHABET.length()));
            String hash=secrets.digest("code:"+date,value);
            byte[] encrypted=crypt(true,room,date,value);
            if (jdbc.update("""
                    insert into room_code(id,room_id,local_date,code_hash,encrypted_code)
                    select ?,?,?,?,? where not exists (
                        select from room_code where room_id=? and
                        ((local_date=? and code_hash=?) or (local_date=? and code_hash=?))
                    ) on conflict do nothing
                    """,randomUUID(),room,date,hash,encrypted,room,
                    date.minusDays(1),secrets.digest("code:"+date.minusDays(1),value),
                    date.plusDays(1),secrets.digest("code:"+date.plusDays(1),value))==1) {
                events.audit("CODE_ROTATE",new Ref("SYSTEM",room),room,null,randomUUID(),null);
                return new Stored(hash,encrypted,1);
            }
        }
        throw new ReservationException(503,"DEPENDENCY_UNAVAILABLE");
    }

    private byte[] crypt(boolean encrypt, UUID room, LocalDate date, byte[] data) {
        try {
            byte[] iv=encrypt ? random.generateSeed(12) : Arrays.copyOf(data,12);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                    new SecretKeySpec(secrets.derive("room-code"),"AES"),new GCMParameterSpec(128,iv));
            cipher.updateAAD((room+":"+date).getBytes(UTF_8));
            if (!encrypt) return cipher.doFinal(data,12,data.length-12);
            byte[] encrypted=cipher.doFinal(data);
            return ByteBuffer.allocate(12+encrypted.length).put(iv).put(encrypted).array();
        } catch (GeneralSecurityException e) {
            throw new ReservationException(503,"DEPENDENCY_UNAVAILABLE");
        }
    }

    CodeMatch match(UUID owner, UUID room, UUID reservation, UUID trace, Instant now, String code) {
        var attempts=jdbc.query("""
                select failed_at from g1_code_failure where owner_id=? and room_id=? and failed_at>?
                order by failed_at desc limit 5
                """, (rs,i) -> rs.getTimestamp(1).toInstant(),owner,room,from(now.minusSeconds(600)));
        if (attempts.size()==5) {
            Instant last=attempts.getFirst();
            if (last.plusSeconds(300).isAfter(now) && last.minusSeconds(300).isBefore(attempts.getLast())) {
                int retry=(int)Math.ceilDiv(Duration.between(now,last.plusSeconds(300)).toNanos(),1_000_000_000L);
                throw new ReservationException(429,"RATE_LIMITED","签到码错误次数过多，请稍后重试",Math.max(1,retry));
            }
        }
        LocalDate date=now.atZone(ZONE).toLocalDate();
        String hash=secrets.digest("code:"+date,code.getBytes(UTF_8));
        boolean valid=MessageDigest.isEqual(ensure(room,date).hash.getBytes(UTF_8),hash.getBytes(UTF_8));
        if (!valid) {
            // The coordinator commits this business refusal before replying. The room lock still serializes attempts.
            jdbc.update("insert into g1_code_failure(id,room_id,owner_id,failed_at) values (?,?,?,?)",
                    randomUUID(),room,owner,from(now));
            events.audit("CHECKIN",new Ref("PERSONAL",reservation),room,owner,trace,"CODE_INVALID");
        }
        return new CodeMatch(room,date,valid);
    }
}
