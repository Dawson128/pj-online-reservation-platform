package cn.edu.campus.reservation.g1.application;

import cn.edu.campus.reservation.g1.api.ReservationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
@Profile("!shell")
final class ReservationSecrets {
    private final byte[] key;

    ReservationSecrets(@Value("${G1_SECRET:}") String secret) { key = secret.getBytes(UTF_8); }

    byte[] derive(String purpose) {
        if (key.length < 32) throw new ReservationException(503,"DEPENDENCY_UNAVAILABLE");
        return mac(key, purpose.getBytes(UTF_8));
    }

    String digest(String purpose, byte[] value) {
        return HexFormat.of().formatHex(mac(derive(purpose),value));
    }

    private static byte[] mac(byte[] key, byte[] value) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key,"HmacSHA256"));
            return hmac.doFinal(value);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
