package studio.catalog;

import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.*;
import com.google.common.hash.*;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Catalog implements InitializingBean {
    public record Pack(long id,String title,int credits,LocalDateTime startsAt,LocalDateTime endsAt,long version) {}
    record Change(long seq,long id,long version) {}
    private final ActivityMapper mapper;
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Cache<Long,Pack> local;
    // Integer keys prevent user-controlled strings from accumulating in the local cache.
    private final BloomFilter<Long> known=BloomFilter.create(Funnels.longFunnel(),100000,0.001);
    private final Object[] locks=new Object[64];
    private final DefaultRedisScript<Long> script=new DefaultRedisScript<>();
    final LongAdder l1=new LongAdder(),l2=new LongAdder(),sql=new LongAdder(),miss=new LongAdder();
    Catalog(ActivityMapper mapper,JdbcTemplate db,StringRedisTemplate redis,TransactionTemplate tx,ObjectMapper json,
            @Value("${SONORA_LOCAL_TTL:5}") long seconds) {
        this.mapper=mapper;this.db=db;this.redis=redis;this.tx=tx;this.json=json;
        local=Caffeine.newBuilder().maximumSize(4096).expireAfterWrite(Duration.ofSeconds(seconds)).build();
        Arrays.setAll(locks,i->new Object());
        script.setLocation(new ClassPathResource("catalog-cache.lua"));script.setResultType(Long.class);
    }
    @Override public void afterPropertiesSet(){refreshIds();}
    // Catalog is provisioned by SQL seed. Discover subsequently provisioned packs on all nodes.
    @Scheduled(fixedDelay=30000) public void refreshIds(){
        db.queryForList("SELECT id FROM studio_activity",Long.class).forEach(known::put);
    }
    List<Long> ids(){return db.queryForList("SELECT activity_id FROM studio_catalog_listing ORDER BY activity_id LIMIT 100",Long.class);}
    private List<String> keys(long id){
        String prefix="sonora:catalog:{"+id+"}:";
        return List.of(prefix+"version",prefix+"detail");
    }
    private Object lock(long id){return locks[Math.floorMod(id,locks.length)];}
    public void invalidated(long id){ synchronized(lock(id)){ local.invalidate(id); } }
    Pack find(long id) throws java.io.IOException {
        if(id<1 || !known.mightContain(id)){miss.increment();throw new ResponseStatusException(HttpStatus.NOT_FOUND,"活动不存在");}
        Pack hit=local.getIfPresent(id);
        if(hit!=null){l1.increment();return hit;}
        synchronized(lock(id)){
            hit=local.getIfPresent(id);
            if(hit!=null){l1.increment();return hit;}
            var keys=keys(id);
            String encoded=redis.opsForValue().get(keys.get(1));
            if(encoded!=null){hit=json.readValue(encoded,Pack.class);l2.increment();}
            else {
                sql.increment();
                Activity a=mapper.selectById(id);
                if(a==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"活动不存在");
                hit=new Pack(a.id,a.title,a.credits,a.startsAt,a.endsAt,a.version);
                long ttl=ThreadLocalRandom.current().nextLong(75,136);
                Long accepted=redis.execute(script,keys,Long.toString(hit.version()),"set",json.writeValueAsString(hit),Long.toString(ttl));
                if(!Long.valueOf(1).equals(accepted)) {
                    // The SQL read overlapped a newer update. Never populate either cache with this row.
                    Activity fresh=mapper.selectById(id);
                    return new Pack(fresh.id,fresh.title,fresh.credits,fresh.startsAt,fresh.endsAt,fresh.version);
                }
            }
            local.put(id,hit);
            return hit;
        }
    }
    void rename(long id,String title,long expected){
        if(title==null || title.isBlank() || title.length()>120)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"标题长度需为1至120");
        Change change=tx.execute(s->{
            if(db.update("UPDATE studio_activity SET title=?,version=version+1 WHERE id=? AND version=?",title,id,expected)!=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"版本已改变或活动不存在");
            db.update("INSERT INTO studio_catalog_event(activity_id,version) VALUES(?,?)",id,expected+1);
            return new Change(db.queryForObject("SELECT LAST_INSERT_ID()",Long.class),id,expected+1);
        });
        invalidated(id);
        try { publish(change); } catch(DataAccessException unavailable) { /* committed outbox is retried below */ }
    }
    private void publish(Change change){
        redis.execute(script,keys(change.id()),Long.toString(change.version()),"invalidate",Long.toString(change.id()),"0");
        db.update("DELETE FROM studio_catalog_event WHERE seq=?",change.seq());
    }
    @Scheduled(fixedDelay=2000) public void retryNotifications(){
        var changes=db.query("SELECT seq,activity_id,version FROM studio_catalog_event ORDER BY seq LIMIT 64",
              (rs,i)->new Change(rs.getLong(1),rs.getLong(2),rs.getLong(3)));
        changes.forEach(this::publish);
    }
// 新增积分包
    void publish(long id, String title, int stock, int credits) {
        if (id <= 0 || title == null || title.isBlank() || title.length() > 120
                || stock <= 0 || credits <= 0) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "请填写有效的包编号、标题、库存和积分");
        }

        try {
            tx.executeWithoutResult(status -> {
                db.update("""
                INSERT INTO studio_activity
                    (id, title, stock, starts_at, ends_at, credits)
                VALUES (?, ?, ?, NOW(3), DATE_ADD(NOW(3), INTERVAL 30 DAY), ?)
                """, id, title.strip(), stock, credits);

                db.update("""
                INSERT INTO studio_catalog_listing (activity_id) VALUES (?)
                """, id);
            });
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这个包编号已使用");
        }

        known.put(id);
    }




}
