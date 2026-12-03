package studio.commerce;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Component
class ActivityQuota {
    private static final DefaultRedisScript<Long> PUBLISH = script("""
        if ARGV[1]=='COLD' and redis.call('EXISTS',KEYS[1]) == 1 then return 0 end
        redis.call('HSET',KEYS[2],ARGV[2],ARGV[3])
        redis.call('PEXPIRE',KEYS[2],300000)
        for i=4,#ARGV,2 do redis.call('HSET',KEYS[2],ARGV[i],ARGV[i+1]) end
        redis.call('RENAME',KEYS[2],KEYS[1])
        redis.call('PERSIST',KEYS[1])
        return 1
        """);
    private static final DefaultRedisScript<Long> RESERVE = script("""
        if redis.call('EXISTS',KEYS[1]) == 0 then return -1 end
        local owner=redis.call('HGET',KEYS[1],ARGV[1])
        if owner == ARGV[2] then return 0 end
        if owner then return 1 end
        local t=redis.call('TIME')
        local now=t[1]*1000+math.floor(t[2]/1000)
        if now < tonumber(redis.call('HGET',KEYS[1],'starts')) then return 2 end
        if now >= tonumber(redis.call('HGET',KEYS[1],'ends')) then return 3 end
        if tonumber(redis.call('HGET',KEYS[1],'stock')) <= 0 then return 4 end
        redis.call('HINCRBY',KEYS[1],'stock',-1)
        redis.call('HSET',KEYS[1],ARGV[1],ARGV[2])
        return 0
        """);
    private static final DefaultRedisScript<Long> RELEASE = script("""
        if redis.call('EXISTS',KEYS[1]) == 0 then return -1 end
        if redis.call('HGET',KEYS[1],ARGV[1]) ~= ARGV[2] then return 0 end
        redis.call('HINCRBY',KEYS[1],'stock',1)
        if ARGV[3] == 'CLOSE' then
            redis.call('HSET', KEYS[1], ARGV[1], 'closed:' .. ARGV[2])
        elseif ARGV[3] == 'REFUND' then
            redis.call('HSET', KEYS[1], ARGV[1], 'refunded:' .. ARGV[2])
        else
            redis.call('HDEL', KEYS[1], ARGV[1])
        end
        return 1
        """);

    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final TransactionTemplate rebuild;

    ActivityQuota(JdbcTemplate db, StringRedisTemplate redis, PlatformTransactionManager tm) {
        this.db = db;
        this.redis = redis;
        this.rebuild = new TransactionTemplate(tm);
        rebuild.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    private static DefaultRedisScript<Long> script(String lua) {
        return new DefaultRedisScript<>(lua, Long.class);
    }

    private String key(long activity) {
        return "sonora:commerce:{" + activity + "}:quota";
    }

    // Run outside the request transaction. The exclusive lock coordinates a cold
    // rebuild with reservations/releases and with any SQL stock changes.
    void initialize(long activity) {
        if (!Boolean.TRUE.equals(redis.hasKey(key(activity)))) publishSnapshot(activity, false);
    }

    boolean repair(long activity) {
        return publishSnapshot(activity, true);
    }

    private boolean publishSnapshot(long activity, boolean repair) {
        String key = key(activity);
        return Boolean.TRUE.equals(rebuild.execute(tx -> {
            List<long[]> settings = db.query("""
                SELECT stock,UNIX_TIMESTAMP(starts_at)*1000,UNIX_TIMESTAMP(ends_at)*1000
                FROM studio_activity WHERE id=? FOR UPDATE
                """, (r,n) -> new long[]{r.getLong(1),r.getLong(2),r.getLong(3)}, activity);
            if (settings.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "活动不存在");
            if (!repair && Boolean.TRUE.equals(redis.hasKey(key))) return true;
            // A crash between Redis reservation and SQL commit can leave NEW with
            // an unconfirmed Redis hold. Let the order reconciler settle it first.
            if (repair && !db.queryForList("""
                    SELECT 1 FROM studio_order_request WHERE activity_id=?
                    AND phase IN ('NEW','RESERVED','READY') LIMIT 1
                    """, Integer.class, activity).isEmpty()) return false;
            long[] row = settings.get(0);
            List<String> args = new ArrayList<>(List.of(repair ? "REPAIR" : "COLD",
                    "starts", String.valueOf(row[1]), "ends", String.valueOf(row[2])));
            db.query("""
                SELECT user_id,request_id FROM studio_order_request
                WHERE activity_id=? AND phase IN ('RESERVED','READY')
                """, r -> {
                    args.add("u:" + r.getLong(1));
                    args.add(r.getString(2));
                    row[0]--;
                }, activity);
            db.query("SELECT user_id,request_id,status FROM studio_order WHERE activity_id=?", r -> {
                args.add("u:" + r.getLong(1));
                args.add(("CLOSED".equals(r.getString(3)) ? "closed:" : "") + r.getString(2));String prefix = switch (r.getString(3)) {
                    case "CLOSED" -> "closed:";
                    case "REFUNDED" -> "refunded:";
                    default -> "";
                };
                args.add(prefix + r.getString(2));            }, activity);
            args.add("stock");
            args.add(Long.toString(Math.max(0,row[0])));
            // Both keys have the same activity hash tag for Redis Cluster.
            Long published = redis.execute(PUBLISH, List.of(key,key + ":staging:" + UUID.randomUUID()), args.toArray());
            if (published == null) throw new IllegalStateException("Redis 未确认库存快照");
            return true;
        }));
    }

    private void shareLock(long activity) {
        db.queryForObject("SELECT id FROM studio_activity WHERE id=? LOCK IN SHARE MODE", Long.class, activity);
    }

    String reserve(long activity, long user, String request) {
        shareLock(activity);
        Long result = redis.execute(RESERVE, List.of(key(activity)), "u:" + user, request);
        if (result == null || result < 0) throw new IllegalStateException("活动库存键需要重建");
        return switch (result.intValue()) {
            case 0 -> null;
            case 1 -> "ALREADY_JOINED";
            case 2 -> "NOT_STARTED";
            case 3 -> "ENDED";
            case 4 -> "SOLD_OUT";
            default -> throw new IllegalStateException("未知预扣结果");
        };
    }

    void release(long activity, long user, String request, String kind) {
        shareLock(activity);
        Long result = redis.execute(RELEASE, List.of(key(activity)), "u:" + user, request, kind);
        if (result == null || result < 0) throw new IllegalStateException("活动库存键需要重建");
    }
}
