package studio.auth;

import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Apply one shared purchase window after MVC and authentication resolve the business identity. */
@Component
public class PurchaseWindow {
    private final DefaultRedisScript<Long> script = new DefaultRedisScript<>();
    private final StringRedisTemplate redis;
    private final int max;
    public PurchaseWindow(StringRedisTemplate redis, @Value("${SONORA_USER_WINDOW_LIMIT:4}") int max) {
        this.redis = redis;
        this.max = max;
        script.setLocation(new ClassPathResource("rate-window.lua"));
        script.setResultType(Long.class);
    }
    public void check(long user, long activity) {
        Long accepted = redis.execute(script, List.of("sonora:limit:" + user + ":" + activity),
                "10000", Integer.toString(max), UUID.randomUUID().toString());
        if (!Long.valueOf(1).equals(accepted))
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "该活动提交过于频繁");
    }
}
