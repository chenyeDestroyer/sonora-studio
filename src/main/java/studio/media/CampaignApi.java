package studio.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import studio.auth.Identity;
import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/campaigns")
class CampaignApi {
    record Instruction(String brief, String campaignId, String instruction) {}
    private final CampaignStore store;
    private final CampaignPlanner planner;
    private final ObjectMapper json;
    CampaignApi(CampaignStore store, CampaignPlanner planner, ObjectMapper json) {
        this.store=store; this.planner=planner; this.json=json;
    }

    @GetMapping List<CampaignStore.Campaign> list(HttpServletRequest req) {return store.list(Identity.user(req));}
    @GetMapping("/{id}") CampaignStore.View view(HttpServletRequest req,@PathVariable String id) {
        return store.view(Identity.user(req),id);
    }

    @PostMapping("/drafts")
    CampaignStore.Saved draft(HttpServletRequest req,@RequestBody Instruction body) {
        long user=Identity.user(req);
        var prior=body.campaignId()==null ? null : store.view(user,body.campaignId());
        if (prior!=null && prior.campaign().revision()==0) throw CampaignStore.bad("请先确认初稿");
        String brief=prior==null ? body.brief() : prior.campaign().brief();
        CampaignStore.checkText(brief,1000,false);
        if (prior!=null) CampaignStore.checkText(body.instruction(),500,false);
        var input=json.createObjectNode().put("brief",brief);
        var previous=prior==null ? null : prior.previous();
        if (previous!=null) {
            input.set("previous",json.valueToTree(previous));
            input.put("instruction",body.instruction());
        }
        var result=planner.plan(input);
        if (result==null || !result.isObject()) throw invalidModel();
        String scope=previous==null ? "BOTH" : result.path("scope").asText("");
        if (!Set.of("IMAGE","AUDIO","BOTH").contains(scope)) throw invalidModel();
        var plan=new CampaignStore.Plan(field(result,"title"),field(result,"details"),field(result,"imagePrompt"),
                field(result,"aspect"),field(result,"script")).merge(scope,previous);
        try {plan.validate();} catch (ResponseStatusException ex) {throw invalidModel();}
        return store.save(user,prior==null?null:prior.campaign(),brief,scope,plan);
    }
    private String field(com.fasterxml.jackson.databind.JsonNode node,String key) {return node.path(key).textValue();}
    private ResponseStatusException invalidModel() {return new ResponseStatusException(HttpStatus.BAD_GATEWAY,"模型草案格式有误，请重新生成草案");}

    @PostMapping("/{id}/drafts/{draftId}/confirm")
    CampaignStore.Draft confirm(HttpServletRequest req,@PathVariable String id,@PathVariable String draftId,
                                @RequestBody CampaignStore.Plan plan,
                                @RequestParam(required=false) String imageModel,
                                @RequestParam(required=false) String audioModel) {
        return store.confirm(Identity.user(req),id,draftId,plan,imageModel,audioModel);
    }
}
