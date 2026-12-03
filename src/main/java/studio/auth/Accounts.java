package studio.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class Accounts {
    public record Credentials(String username, String password) {}
    public record Session(String token, long userId) {}
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(11);
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    public Accounts(JdbcTemplate db, TransactionTemplate tx, StringRedisTemplate redis) {
        this.db = db;
        this.tx = tx;
        this.redis = redis;
    }
    private void validate(Credentials c) {
        if (c.username() == null || !c.username().matches("[a-zA-Z0-9_]{3,48}") ||
            c.password() == null || c.password().length() < 8 || c.password().getBytes(StandardCharsets.UTF_8).length > 72)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"用户名用3至48位字母、数字或下划线，密码至少8位且不超过72字节");
    }
    static String sessionKey(String token) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return "sonora:session:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private Session session(long id) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        redis.opsForValue().set(sessionKey(token), Long.toString(id), Duration.ofHours(12));
        return new Session(token,id);
    }
    @PostMapping("/auth/register")
    public Session register(@RequestBody Credentials c) {
        validate(c);
        String hash = encoder.encode(c.password());
        try {
            long id = tx.execute(s -> {
                db.update("INSERT INTO studio_user(username,password_hash) VALUES(?,?)",c.username(),hash);
                long user = db.queryForObject("SELECT id FROM studio_user WHERE username=?", Long.class,c.username());
                db.update("INSERT INTO studio_wallet(user_id,credits) VALUES(?,0)",user);
                return user;
            });
            return session(id);
        } catch (DuplicateKeyException e) { throw new ResponseStatusException(HttpStatus.CONFLICT,"用户名已注册"); }
    }
    @PostMapping("/auth/login")
    public Session login(@RequestBody Credentials c) {
        validate(c);
        var rows = db.queryForList("SELECT id,password_hash FROM studio_user WHERE username=?", c.username());
        if (rows.isEmpty() || !encoder.matches(c.password(), (String)rows.get(0).get("password_hash")))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"登录失败");
        return session(((Number)rows.get(0).get("id")).longValue());
    }
    @GetMapping("/me")
    public Map<String,Object> me(HttpServletRequest request) {
        return db.queryForMap("SELECT user_id AS userId,credits FROM studio_wallet WHERE user_id=?",Identity.user(request));
    }
    @PostMapping("/auth/logout")
    public void logout(@RequestHeader("Authorization") String authorization) {
        if (authorization.startsWith("Bearer ")) redis.delete(sessionKey(authorization.substring(7)));
    }
}
