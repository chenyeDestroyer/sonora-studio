package studio.media;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class WorkStore {
    public record Request(String requestId, String kind, String prompt,
                          @JsonDeserialize(using = WorkOptions.InputReader.class) JsonNode options) {}
    public record Work(String id, String requestId, String kind, String prompt, String status,
                       int cost, String createdAt, String error, String fileUrl, ObjectNode options) {}
    record Job(String id, String kind, String prompt, String attempt, ObjectNode options) {}
    record FileRef(String id, String kind, String attempt) {}

    private final JdbcTemplate db;

    public WorkStore(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional
    public Work create(long user, Request body) {
        if (body == null || body.requestId() == null || !body.requestId().matches("[a-zA-Z0-9_.:-]{1,96}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "requestId 格式有误");
        }
        boolean image = "IMAGE".equals(body.kind());
        String prompt = body.prompt() == null ? "" : body.prompt().strip();
        if ((!image && !"AUDIO".equals(body.kind())) || prompt.isBlank() ||
                prompt.codePointCount(0, prompt.length()) > (image ? 1000 : 500)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "检查作品类型和提示词长度");
        }
        var options = WorkOptions.normalize(body.kind(), body.options());
        // Serialize submissions for the same wallet before checking its idempotency key.
        var wallet = db.queryForList("select credits from studio_wallet where user_id=? for update", Integer.class, user);
        if (wallet.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "积分账户不存在");
        var previous = db.query("select * from studio_work where user_id=? and request_id=?",
                WorkStore::map, user, body.requestId());
        if (!previous.isEmpty()) {
            Work existing = previous.get(0);
            if (!existing.kind().equals(body.kind()) || !existing.prompt().equals(prompt) || !existing.options().equals(options)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "requestId 已用于其他内容");
            }
            return existing;
        }
        if (options.has("model") && !ApiModels.forKind(body.kind()).contains(options.get("model").textValue())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "此模型未配置或不支持当前作品类型");
        }
        int cost = image ? 2 : 1;
        if (db.update("update studio_wallet set credits=credits-? where user_id=? and credits>=?", cost, user, cost) == 0) {
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "积分不足");
        }
        String id = UUID.randomUUID().toString();
        db.update("insert into studio_work(id,user_id,request_id,kind,prompt,status,cost,generation_options) values(?,?,?,?,?,'QUEUED',?,?)",
                id, user, body.requestId(), body.kind(), prompt, cost, options.toString());
        return db.queryForObject("select * from studio_work where id=?", WorkStore::map, id);
    }

    public List<Work> list(long user) {
        return db.query("select * from studio_work where user_id=? order by created_at desc,id desc", WorkStore::map, user);
    }

    private static Work map(ResultSet rs, int row) throws SQLException {
        String id = rs.getString("id");
        String status = rs.getString("status");
        return new Work(id, rs.getString("request_id"), rs.getString("kind"), rs.getString("prompt"), status,
                rs.getInt("cost"), rs.getTimestamp("created_at").toLocalDateTime().toString(),
                rs.getString("error_message"), "SUCCEEDED".equals(status) ? "/api/works/" + id + "/file" : null,
                WorkOptions.stored(rs.getString("kind"), rs.getString("generation_options")));
    }

    public FileRef ownedFile(long user, String id) {
        return db.query("select id,kind,attempt from studio_work where id=? and user_id=? and status='SUCCEEDED'",
                (rs, row) -> new FileRef(rs.getString(1), rs.getString(2), rs.getString(3)), id, user)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @Transactional
    public Job claim() {
        // A process can die at any point. Expired leases allow recovery after a restart.
        var jobs = db.query("""
                select id,kind,prompt,generation_options from studio_work where status='QUEUED'
                   or (status='RUNNING' and lease_until<current_timestamp(6))
                order by created_at,id limit 1 for update skip locked
                """, (rs, row) -> new Job(rs.getString("id"), rs.getString("kind"), rs.getString("prompt"),
                        UUID.randomUUID().toString(), WorkOptions.stored(rs.getString("kind"), rs.getString("generation_options"))));
        if (jobs.isEmpty()) return null;
        Job job = jobs.get(0);
        db.update("update studio_work set status='RUNNING',attempt=?,lease_until=date_add(now(6),interval 75 second) where id=?",
                job.attempt(), job.id());
        return job;
    }

    public boolean renew(Job job) {
        return db.update("update studio_work set lease_until=date_add(now(6), interval 75 second) where id=? and status='RUNNING' and attempt=?",
                job.id(), job.attempt()) == 1;
    }

    public boolean succeed(Job job) {
        return db.update("update studio_work set status='SUCCEEDED',lease_until=null where id=? and status='RUNNING' and attempt=?",
                job.id(), job.attempt()) == 1;
    }

    @Transactional
    public void fail(Job job) {
        int changed = db.update("""
                update studio_work set status='FAILED',lease_until=null,error_message='生成失败，积分已退回'
                where id=? and status='RUNNING' and attempt=?
                """, job.id(), job.attempt());
        if (changed == 1 && db.update("""
                update studio_wallet w join studio_work j on j.user_id=w.user_id
                set w.credits=w.credits+j.cost where j.id=?
                """, job.id()) != 1) {
            throw new IllegalStateException("Refund account missing");
        }
    }
}
