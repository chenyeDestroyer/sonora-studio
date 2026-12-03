package studio.media;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class CampaignStore {
    public record Plan(String title, String details, String imagePrompt, String aspect, String script) {
        Plan merge(String scope, Plan previous) {
            if (previous == null || "BOTH".equals(scope)) return this;
            if ("IMAGE".equals(scope)) return new Plan(title, details, imagePrompt, aspect, previous.script);
            return new Plan(previous.title, previous.details, previous.imagePrompt, previous.aspect, script);
        }
        void validate() {
            checkText(title, 32, false);
            checkText(details, 80, true);
            checkText(imagePrompt, 1000, false);
            checkText(script, 180, false);
            if (aspect == null || !Set.of("1:1","3:4","4:3").contains(aspect)) throw bad("请选择有效画幅");
        }
    }
    public record Campaign(String id, String brief, int revision) {}
    public record Draft(String id, int baseRevision, Integer revision, String scope, Plan plan,
                        String imageId, String imageStatus, String audioId, String audioStatus) {}
    public record View(Campaign campaign, List<Draft> drafts, String currentImage, String currentAudio) {
        Plan previous() {
            var confirmed = drafts.stream().filter(d -> d.revision != null).toList();
            if (confirmed.isEmpty()) return null;
            var image = confirmed.stream().filter(d -> d.imageId != null && d.imageId.equals(currentImage))
                    .findFirst().orElse(confirmed.get(0)).plan;
            var audio = confirmed.stream().filter(d -> d.audioId != null && d.audioId.equals(currentAudio))
                    .findFirst().orElse(confirmed.get(0)).plan;
            return image.merge("IMAGE", audio);
        }
    }
    private final JdbcTemplate db;
    private final WorkStore works;
    private final ObjectMapper json;

    CampaignStore(JdbcTemplate db, WorkStore works, ObjectMapper json) {
        this.db = db; this.works = works; this.json = json;
    }

    static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    static void checkText(String text, int max, boolean optional) {
        if (text == null || (!optional && text.isBlank()) || text.codePointCount(0,text.length()) > max)
            throw bad("请检查草案文字长度");
    }
    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "素材或草案不存在");
    }
    private static ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "素材版本已更新，请基于最新版本修改");
    }

    List<Campaign> list(long user) {
        return db.query("select id,brief,revision from studio_campaign where user_id=? order by created_at desc",
                (r,n) -> new Campaign(r.getString(1), r.getString(2), r.getInt(3)), user);
    }

    private Campaign owned(long user, String id, boolean lock) {
        return db.query("select id,brief,revision from studio_campaign where id=? and user_id=?" + (lock ? " for update" : ""),
                (r,n) -> new Campaign(id,r.getString(2),r.getInt(3)),id,user).stream().findFirst().orElseThrow(CampaignStore::missing);
    }

    private List<Draft> drafts(String id) {
        return db.query("""
                select d.*,i.status image_status,a.status audio_status from studio_campaign_draft d
                left join studio_work i on i.id=d.image_id left join studio_work a on a.id=d.audio_id
                where d.campaign_id=? order by d.revision desc,d.created_at desc
                """, (r,n) -> {
            try {
                return new Draft(r.getString("id"), r.getInt("base_revision"), r.getObject("revision",Integer.class),
                        r.getString("scope"),json.readValue(r.getString("plan"),Plan.class),r.getString("image_id"),
                        r.getString("image_status"),r.getString("audio_id"),r.getString("audio_status"));
            } catch (JsonProcessingException e) {throw new java.sql.SQLException("Invalid campaign plan", e);}
        }, id);
    }

    @Transactional(readOnly=true)
    public View view(long user, String id) {
        var campaign = owned(user,id,false);
        var drafts = drafts(id);
        var image = drafts.stream().filter(d -> "SUCCEEDED".equals(d.imageStatus)).map(Draft::imageId).findFirst();
        var audio = drafts.stream().filter(d -> "SUCCEEDED".equals(d.audioStatus)).map(Draft::audioId).findFirst();
        return new View(campaign,drafts,image.orElse(null),audio.orElse(null));
    }

    private String encode(Plan plan) {
        try {return json.writeValueAsString(plan);}
        catch (JsonProcessingException e) {throw new IllegalStateException(e);}
    }

    public record Saved(String campaignId, String draftId) {}
    @Transactional
    public Saved save(long user, Campaign parent, String brief, String scope, Plan plan) {
        String id;
        int base = 0;
        if (parent == null) {
            id = UUID.randomUUID().toString();
            db.update("insert into studio_campaign(id,user_id,brief) values(?,?,?)",id,user,brief);
        } else {
            id = parent.id;
            base = owned(user,id,true).revision;
            if (base != parent.revision) throw stale();
        }
        String draftId = UUID.randomUUID().toString();
        db.update("insert into studio_campaign_draft(id,campaign_id,base_revision,scope,plan) values(?,?,?,?,?)",
                draftId,id,base,scope,encode(plan));
        return new Saved(id,draftId);
    }

    private boolean sameModel(String workId, String model) {
        if (workId == null) return model == null;
        String stored = db.queryForObject("select json_unquote(json_extract(generation_options,'$.model')) from studio_work where id=?",
                String.class,workId);
        return java.util.Objects.equals(model,stored);
    }

    @Transactional
    public Draft confirm(long user, String id, String draftId, Plan edit, String imageModel, String audioModel) {
        var campaign = owned(user,id,true);
        var draft = drafts(id).stream().filter(d -> d.id.equals(draftId)).findFirst().orElseThrow(CampaignStore::missing);
        if (edit == null) throw bad("请提交已确认的草案");
        var plan = edit.merge(draft.scope,draft.plan);
        plan.validate();
        if (draft.revision != null) {
            if (!plan.equals(draft.plan) || !sameModel(draft.imageId,imageModel) || !sameModel(draft.audioId,audioModel)) throw new ResponseStatusException(HttpStatus.CONFLICT,"这份草案已确认，修改内容请新建版本");
            return draft;
        }
        if (draft.baseRevision != campaign.revision) throw stale();
        if (("IMAGE".equals(draft.scope) && audioModel != null) || ("AUDIO".equals(draft.scope) && imageModel != null))
            throw bad("请选择本次生成范围内的模型");
        String image = null, audio = null;
        if (!"AUDIO".equals(draft.scope)) {
            var opts = json.createObjectNode().put("aspect",plan.aspect).put("posterTitle",plan.title).put("posterDetails",plan.details);
            if (imageModel != null) opts.put("model",imageModel);
            image = works.create(user,new WorkStore.Request("poster:"+draftId,"IMAGE",plan.imagePrompt,opts)).id();
        }
        if (!"IMAGE".equals(draft.scope))
            audio = works.create(user,new WorkStore.Request("voice:"+draftId,"AUDIO",plan.script,
                    audioModel == null ? null : json.createObjectNode().put("model",audioModel))).id();
        int next = campaign.revision + 1;
        db.update("update studio_campaign_draft set revision=?,plan=?,image_id=?,audio_id=? where id=?",
                next,encode(plan),image,audio,draftId);
        db.update("update studio_campaign set revision=? where id=?",next,id);
        return new Draft(draftId,draft.baseRevision,next,draft.scope,plan,image,image==null?null:"QUEUED",audio,audio==null?null:"QUEUED");
    }
}
