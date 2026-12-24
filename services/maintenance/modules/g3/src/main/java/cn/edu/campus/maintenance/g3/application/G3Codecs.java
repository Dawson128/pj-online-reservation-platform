package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.api.G3Enabled;
import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.*;

/** Canonical HMAC is used for private request bodies; credentials never enter a stored command. */
@Component
@G3Enabled
public class G3Codecs {
    private final ObjectMapper mapper;
    private final byte[] key;
    @org.springframework.beans.factory.annotation.Autowired
    public G3Codecs(ObjectMapper mapper, Environment environment) {
        this(mapper, environment.getRequiredProperty("G3_IDEMPOTENCY_HMAC_KEY"));
    }
    public G3Codecs(ObjectMapper mapper, String secret) {
        if(secret==null||secret.length()<32||secret.length()>256)
            throw new IllegalStateException("G3_IDEMPOTENCY_HMAC_KEY must be a private 32-256 character value");
        this.mapper=mapper.rebuild().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
        this.key=secret.getBytes(StandardCharsets.UTF_8);
    }
    public String json(Object value) { return mapper.writeValueAsString(value); }
    public <T> T read(String value, Class<T> type) { return mapper.readValue(value, type); }
    public JsonNode tree(Object value) { return mapper.valueToTree(value); }
    @SuppressWarnings("unchecked")
    public Map<String,Object> body(byte[] bytes) {
        if(bytes==null||bytes.length==0||bytes.length>65536) throw WorkFailure.invalid("body","请求正文须为1—65536字节的JSON对象");
        try {
            Object parsed=mapper.readValue(bytes, Object.class);
            if(!(parsed instanceof Map<?,?>)) throw WorkFailure.invalid("body","请求正文须为JSON对象");
            return (Map<String,Object>) parsed;
        } catch(WorkFailure error) { throw error; }
        catch(RuntimeException error) { throw WorkFailure.invalid("body","JSON格式无效或包含重复字段"); }
    }
    public String digest(Object value) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(json(canonical(value)).getBytes(StandardCharsets.UTF_8)));
        } catch(GeneralSecurityException unavailable) { throw new IllegalStateException("Standard HMAC unavailable", unavailable); }
    }
    public boolean sameDigest(String first, String second) {
        return first!=null&&second!=null&&MessageDigest.isEqual(first.getBytes(StandardCharsets.US_ASCII), second.getBytes(StandardCharsets.US_ASCII));
    }
    private Object canonical(Object value) {
        if(value instanceof Map<?,?> map) {
            var ordered=new TreeMap<String,Object>();
            map.forEach((k,v)->ordered.put((String)k, canonical(v))); return ordered;
        }
        if(value instanceof List<?> list) return list.stream().map(this::canonical).toList();
        return value;
    }
}
