package studio.commerce;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class OrderLedger {
    record Intent(String id, long activity, long user, String phase) {}
    record View(// 接口返回给浏览器的订单信息单 前端这里之后局可以通过order.字段来进行读取了
            String requestId,
            long activityId,
            String status,
            String reason,
            Integer credits,
            Instant expiresAt,
            Instant paidAt,
            Instant refundUntil,
            Instant refundedAt
    ) {}
    record Event(long id, String requestId, String kind) {}
    enum SendAction { NONE, SEND, RECOVER }
    private final JdbcTemplate db;
    private final ActivityQuota quota;
    final TransactionTemplate tx;
    private final int ttl;
    private final int retry;
    private final int maxAttempts;

    OrderLedger(JdbcTemplate db, ActivityQuota quota, PlatformTransactionManager tm,
                @Value("${SONORA_ORDER_TTL_SECONDS:900}") int ttl,
                @Value("${SONORA_ORDER_RETRY_SECONDS:30}") int retry,
                @Value("${SONORA_ORDER_MAX_ATTEMPTS:4}") int maxAttempts) {
        if (ttl < 1 || retry < 1 || maxAttempts < 1) throw new IllegalArgumentException("订单超时、重试间隔和尝试上限须为正整数");
        this.db = db;
        this.quota = quota;
        this.ttl = ttl;
        this.retry = retry;
        this.maxAttempts = maxAttempts;
        this.tx = new TransactionTemplate(tm);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    void register(String id, long activity, long user) {
        quota.initialize(activity);
        // A durable intent makes a crash immediately after the Redis script replayable.
        db.update("""
            INSERT INTO studio_order_request(request_id,activity_id,user_id,phase)
            VALUES(?,?,?,'NEW') ON DUPLICATE KEY UPDATE request_id=request_id
            """, id, activity, user);
        Intent i = intent(id,false);
        if (i.user()!=user || i.activity()!=activity)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"请求编号已用于其他订单");
    }

    private Intent map(ResultSet r, int n) throws SQLException {
        return new Intent(r.getString(1), r.getLong(2), r.getLong(3), r.getString(4));
    }

    Intent intent(String id, boolean lock) {
        var rows = db.query("SELECT request_id,activity_id,user_id,phase FROM studio_order_request WHERE request_id=?" +
            (lock ? " FOR UPDATE" : ""), this::map, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // Claim a bounded send attempt. READY requests are sent again if an accepted
    // transaction message has not reached the consumer by retry_at.
    SendAction claimSend(String id) {
        Intent known = intent(id,false);
        if (known == null) return SendAction.NONE;
        if ("NEW".equals(known.phase())) quota.initialize(known.activity());
        return tx.execute(t -> {
            Intent i = intent(id,true);
            if ("NEW".equals(i.phase())) {
                String reason = quota.reserve(i.activity(),i.user(),id);
                if (reason != null) {
                    reject(id,reason);
                    return SendAction.NONE;
                }
                db.update("UPDATE studio_order_request SET phase='RESERVED' WHERE request_id=?",id);
            }
            int expired = db.update("""
                UPDATE studio_order_request SET phase='REJECTED',reason='DELIVERY_TIMEOUT'
                WHERE request_id=? AND phase='RESERVED' AND send_attempts>=? AND retry_at<=NOW(3)
                """,id,maxAttempts);
            if (expired==1) {
                enqueue(id,"RELEASE");
                return SendAction.NONE;
            }
            if ("READY".equals(i.phase()) && db.update("""
                UPDATE studio_order_request SET retry_at=TIMESTAMPADD(SECOND,?,NOW(3))
                WHERE request_id=? AND send_attempts>=? AND retry_at<=NOW(3)
                """,retry,id,maxAttempts)==1) return SendAction.RECOVER;
            int claimed = db.update("""
                UPDATE studio_order_request SET retry_at=TIMESTAMPADD(SECOND,?,NOW(3)),send_attempts=send_attempts+1
                WHERE request_id=? AND phase IN ('RESERVED','READY') AND retry_at<=NOW(3)
                """,retry,id);
            return claimed==1 ? SendAction.SEND : SendAction.NONE;
        });
    }

    private void reject(String id,String reason) {
        db.update("UPDATE studio_order_request SET phase='REJECTED',reason=? WHERE request_id=?",reason,id);
    }

    String localCommit(String id) {
        return tx.execute(t -> {
            Intent i=intent(id,true);
            if (i==null) return "MISSING";
            if ("RESERVED".equals(i.phase())) {
                db.update("UPDATE studio_order_request SET phase='READY' WHERE request_id=?",id);
                return "READY";
            }
            return i.phase();
        });
    }

    void consume(String id) {
        consume(id,false);
    }

    void recoverCommitted(String id) {
        consume(id,true);
    }

    private void consume(String id, boolean recovered) {
        tx.executeWithoutResult(t -> {
            Intent i = intent(id,true);
            if (i==null) throw new IllegalStateException("订单请求不存在");
            if ("DONE".equals(i.phase()) || "REJECTED".equals(i.phase())) return;
            if (!"READY".equals(i.phase())) throw new IllegalStateException("事务消息尚未提交");
            db.update("INSERT INTO studio_consumed_event(event_key) VALUES(?)", "create:"+id);
            if (recovered) db.update("INSERT INTO studio_consumed_event(event_key) VALUES(?)","recover:"+id);
            int credits = db.queryForObject("SELECT credits FROM studio_activity WHERE id=? FOR UPDATE",Integer.class,i.activity());
            boolean duplicate = !db.queryForList(
                "SELECT request_id FROM studio_order WHERE activity_id=? AND user_id=?",String.class,i.activity(),i.user()).isEmpty();
            if (duplicate || db.update("UPDATE studio_activity SET stock=stock-1 WHERE id=? AND stock>0",i.activity())!=1) {
                reject(id,duplicate ? "ALREADY_JOINED" : "SOLD_OUT");
                enqueue(id,"RELEASE");
                return;
            }
            db.update("""
                INSERT INTO studio_order(request_id,activity_id,user_id,status,credits,expires_at)
                VALUES(?,?,?,'PENDING_PAYMENT',?,TIMESTAMPADD(SECOND,?,NOW(3)))
                """,id,i.activity(),i.user(),credits,ttl);
            db.update("UPDATE studio_order_request SET phase='DONE' WHERE request_id=?",id);
            enqueue(id, "EXPIRY");
        });
    }

    private void enqueue(String id, String kind) {
        db.update("INSERT INTO studio_order_outbox(request_id,kind) VALUES(?,?)",id,kind);
    }

    enum CloseSource { DELAY, SCAN, PAY, OUTBOX }

    void closeDue(String id,CloseSource source) {
        tx.executeWithoutResult(t -> closeLocked(id,source));
    }

    private boolean closeLocked(String id, CloseSource source) {
        if (db.update("""
            UPDATE studio_order SET status='CLOSED',closed_at=NOW(3)
            WHERE request_id=? AND status='PENDING_PAYMENT' AND expires_at<=NOW(3)
            """,id)!=1) return false;
        db.update("""
            UPDATE studio_activity a JOIN studio_order o ON a.id=o.activity_id
            SET a.stock=a.stock+1 WHERE o.request_id=?
            """, id);
        db.update("INSERT INTO studio_consumed_event(event_key) VALUES(?)","close:"+id);
        db.update("INSERT INTO studio_consumed_event(event_key) VALUES(?)",
            "close-" + source.name().toLowerCase(java.util.Locale.ROOT) + ":" + id);
        enqueue(id,"CLOSE");
        return true;
    }

    View pay(String id,long user) {
        tx.executeWithoutResult(t -> {
            var orders = db.queryForList("SELECT credits FROM studio_order WHERE request_id=? AND user_id=? FOR UPDATE",
                Integer.class,id,user);
            if (orders.isEmpty()) {
                view(id,user); // Preserve ownership filtering for unknown IDs.
                throw new ResponseStatusException(HttpStatus.CONFLICT,"订单暂不可支付");
            }
            if (closeLocked(id,CloseSource.PAY)) return;
            if (db.update("""
                UPDATE studio_order o
                SET o.status = 'PAID',
                    o.paid_at = NOW(3),
                    o.refund_until = (
                        SELECT a.ends_at
                        FROM studio_activity a   -- 去找活动的截止时间
                        WHERE a.id = o.activity_id
                    )
                WHERE o.request_id = ?
                  AND o.status = 'PENDING_PAYMENT'
                  AND o.expires_at > NOW(3)
                """, id) == 1) {
                db.update("""
                    INSERT INTO studio_wallet(user_id,credits) VALUES(?,?)
                    ON DUPLICATE KEY UPDATE credits=credits+VALUES(credits)
                    """,user,orders.get(0));
            } else {
                // expires_at can elapse between the two UPDATE statements.
                closeLocked(id,CloseSource.PAY);
            }
        });
        return view(id,user);
    }

    private record RefundOrder(
            long activityId,
            int credits,
            String status,
            boolean withinWindow
    ) {}

    View refund(String id, long user) {
        tx.executeWithoutResult(t -> {
            // 1. 只查当前登录用户自己的订单，并锁住这张订单。
            var orders = db.query("""
            SELECT activity_id, credits, status,
                   refund_until > NOW(3) AS within_window
            FROM studio_order
            WHERE request_id = ? AND user_id = ?
            FOR UPDATE
            """,
                    (row, n) -> new RefundOrder(
                            row.getLong("activity_id"),
                            row.getInt("credits"),
                            row.getString("status"),
                            row.getBoolean("within_window")
                    ),
                    id, user
            );

            if (orders.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "订单不存在");
            }

            RefundOrder order = orders.get(0);

            // 上次可能已经退款成功，只是浏览器没有收到响应。
            if ("REFUNDED".equals(order.status())) {
                return;
            }
            if (!"PAID".equals(order.status())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "只有已支付订单可以退款");
            }
            if (!order.withinWindow()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该订单没有有效的退款期限，或退款期已结束");
            }

            // 2. 锁住同一用户的钱包。创建作品时也会先锁这一行。
            db.queryForObject("""
            SELECT user_id FROM studio_wallet
            WHERE user_id = ? FOR UPDATE
            """, Long.class, user);

            Boolean busy = db.queryForObject("""
            SELECT EXISTS(
                SELECT 1 FROM studio_work
                WHERE user_id = ? AND status IN ('QUEUED', 'RUNNING')
            )
            """, Boolean.class, user);

            if (Boolean.TRUE.equals(busy)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "还有作品在排队或生成，请完成后再申请退款");
            }

            // 3. 等钱包锁的这段时间里可能刚好到期，所以真正改状态时再检查一次。
            int changed = db.update("""
            UPDATE studio_order
            SET status = 'REFUNDED', refunded_at = NOW(3)
            WHERE request_id = ? AND user_id = ?
              AND status = 'PAID' AND refund_until > NOW(3)
            """, id, user);

            if (changed != 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "退款期已结束");
            }

            // 4. 从钱包扣回这笔订单原来发放的积分。
            int debited = db.update("""
            UPDATE studio_wallet
            SET credits = credits - ?
            WHERE user_id = ? AND credits >= ?
            """, order.credits(), user, order.credits());

            if (debited != 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "钱包余额不足，无法整包退款");
            }

            // 5. MySQL 库存加一，同时登记 Redis 库存归还待办。
            int restored = db.update("""
            UPDATE studio_activity SET stock = stock + 1 WHERE id = ?
            """, order.activityId());

            if (restored != 1) {
                throw new IllegalStateException("退款订单对应的活动不存在");
            }
            enqueue(id, "REFUND");
        });

        return view(id, user);
    }



    private static final String SELECT_VIEW = """
    SELECT r.request_id, r.activity_id,
           COALESCE(o.status, IF(r.phase='REJECTED','REJECTED','PROCESSING')) AS status,
           r.reason, o.credits,
           UNIX_TIMESTAMP(o.expires_at) * 1000 AS expires_ms,
           UNIX_TIMESTAMP(o.paid_at) * 1000 AS paid_ms,
           UNIX_TIMESTAMP(o.refund_until) * 1000 AS refund_until_ms,
           UNIX_TIMESTAMP(o.refunded_at) * 1000 AS refunded_ms
    FROM studio_order_request r
    LEFT JOIN studio_order o ON r.request_id = o.request_id
    """;

    private Instant readTime(ResultSet row, String column) throws SQLException {
        Long millis = row.getObject(column, Long.class);
        return millis == null ? null : Instant.ofEpochMilli(millis);
    }

    private View mapView(ResultSet row, int rowNumber) throws SQLException {
        return new View(
                row.getString("request_id"),
                row.getLong("activity_id"),
                row.getString("status"),
                row.getString("reason"),
                row.getObject("credits", Integer.class),
                readTime(row, "expires_ms"),
                readTime(row, "paid_ms"),
                readTime(row, "refund_until_ms"),
                readTime(row, "refunded_ms")
        );
    }

    List<View> history(long user) {
        return db.query(SELECT_VIEW+" WHERE r.user_id=? ORDER BY r.created_at DESC,r.request_id DESC LIMIT 40",this::mapView,user);
    }

    View view(String id,long user) {
        var rows = db.query(SELECT_VIEW+" WHERE r.request_id=? AND r.user_id=?",this::mapView,id,user);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"订单不存在");
        return rows.get(0);
    }

    List<String> staleRequests() {
        return db.queryForList("""
            SELECT request_id FROM studio_order_request WHERE phase IN ('NEW','RESERVED','READY') AND retry_at<=NOW(3)
            ORDER BY retry_at,request_id LIMIT 100
            """,String.class);
    }

    List<String> overdueOrders() {
        return db.queryForList("""
            SELECT request_id FROM studio_order WHERE status='PENDING_PAYMENT' AND expires_at<=NOW(3)
            ORDER BY expires_at,request_id LIMIT 100
            """,String.class);
    }

    List<Event> dueEvents() {
        return db.query("""
            SELECT id,request_id,kind FROM studio_order_outbox WHERE sent=0 AND retry_at<=NOW(3)
            ORDER BY retry_at,id LIMIT 100
            """,(r,n) -> new Event(r.getLong(1),r.getString(2),r.getString(3)));
    }

    boolean claimEvent(long id) {
        return db.update("""
            UPDATE studio_order_outbox SET attempts=attempts+1,retry_at=TIMESTAMPADD(SECOND,?,NOW(3))
            WHERE id=? AND sent=0 AND retry_at<=NOW(3)
            """,retry,id)==1;
    }

    void completeEvent(long id) {
        db.update("UPDATE studio_order_outbox SET sent=1 WHERE id=?",id);
    }

    long remainingMillis(String id) {
        return db.queryForObject("""
            SELECT GREATEST(0,TIMESTAMPDIFF(MICROSECOND,NOW(3),expires_at) DIV 1000)
            FROM studio_order WHERE request_id=?
            """,Long.class,id);
    }

    void release(Event event) {
        Intent i = intent(event.requestId(),false);
        quota.initialize(i.activity());
        tx.executeWithoutResult(t -> {
            quota.release(i.activity(),i.user(),i.id(),event.kind());
            completeEvent(event.id());
        });
    }
}
