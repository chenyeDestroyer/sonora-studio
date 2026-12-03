package studio.catalog;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Bestsellers {
    public record Entry(String activityId, String title, long paidOrders) {}
    public record Ranking(Instant asOf, List<Entry> items) {}

    private static final Logger log = LoggerFactory.getLogger(Bestsellers.class);
    private static final String KEY = "sonora:rank:{paid-7d}";
    private static final List<String> READ_KEYS = List.of(KEY, KEY + ":meta");
    private static final List<String> WRITE_KEYS =
            List.of(KEY, KEY + ":meta", KEY + ":next", KEY + ":next-meta");
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> publish =
            script("bestsellers-publish.lua", Long.class);
    private final DefaultRedisScript<List> read =
            script("bestsellers-read.lua", List.class);

    private static <T> DefaultRedisScript<T> script(String file, Class<T> resultType) {
        var script = new DefaultRedisScript<T>();
        script.setLocation(new ClassPathResource(file));
        script.setResultType(resultType);
        return script;
    }

    Bestsellers(JdbcTemplate db, StringRedisTemplate redis) {
        this.db = db;
        this.redis = redis;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "0 * * * * *")
    public void refresh() {
        try {
            long cutoff = db.queryForObject(
                    "SELECT CAST(UNIX_TIMESTAMP(NOW(3)) * 1000 AS UNSIGNED)", Long.class);
            var rows = db.query("""
                    SELECT o.activity_id, a.title, COUNT(*) AS paid_orders
                    FROM studio_order o
                    JOIN studio_catalog_listing l ON l.activity_id = o.activity_id
                    JOIN studio_activity a ON a.id = o.activity_id
                    WHERE o.status = 'PAID'
                      AND o.paid_at > FROM_UNIXTIME(? / 1000.0) - INTERVAL 7 DAY
                      AND o.paid_at <= FROM_UNIXTIME(? / 1000.0)
                    GROUP BY o.activity_id, a.title
                    ORDER BY paid_orders DESC, o.activity_id ASC
                    LIMIT 10
                    """, (rs, i) -> new Entry(rs.getString("activity_id"),
                    rs.getString("title"), rs.getLong("paid_orders")), cutoff, cutoff);
            var args = new ArrayList<String>();
            args.add(Long.toString(cutoff));
            for (var row : rows) {
                args.add(row.activityId());
                args.add(Long.toString(row.paidOrders()));
                args.add(row.title());
            }
            redis.execute(publish, WRITE_KEYS, args.toArray());
        } catch (org.springframework.dao.DataAccessException e) {
            log.warn("Could not refresh the seven-day bestseller ranking", e);
        }
    }

    Ranking current() {
        List<?> values = redis.execute(read, READ_KEYS);
        if (values == null || values.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "热销榜尚未就绪");
        }
        var items = new ArrayList<Entry>();
        for (int i = 1; i < values.size(); i += 3) {
            items.add(new Entry((String) values.get(i), (String) values.get(i + 2),
                    Long.parseLong((String) values.get(i + 1))));
        }
        // Redis orders equal scores by member text. The catalog uses numeric IDs.
        items.sort(Comparator.comparingLong(Entry::paidOrders).reversed()
                .thenComparingLong(entry -> Long.parseLong(entry.activityId())));
        return new Ranking(Instant.ofEpochMilli(Long.parseLong((String) values.get(0))), items);
    }
}
