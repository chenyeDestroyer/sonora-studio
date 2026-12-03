(() => {
  const select = el("campaignSelect"), form = el("campaignEdit"), brief = el("campaignBrief");
  const status = message => { el("campaignStatus").textContent = message; };
  let session = null, selected = "", active = null, waiting = false, running = false, generation = 0;
  const key = () => "sonora-campaign:" + userId;
  const scopeNames = {BOTH:"海报与配音", IMAGE:"仅海报", AUDIO:"仅配音"};
  const costs = {BOTH:3, IMAGE:2, AUDIO:1};
  function edit(draft) {
    active = draft;
    form.hidden = !draft;
    if (!draft) return;
    const plan = draft.plan;
    el("posterTitle").value = plan.title;
    el("posterDetails").value = plan.details;
    el("imagePrompt").value = plan.imagePrompt;
    el("posterAspect").value = plan.aspect;
    el("voiceScript").value = plan.script;
    for (const [id, hidden] of [["posterFields",draft.scope==="AUDIO"],["voiceFields",draft.scope==="IMAGE"]]) {
      el(id).disabled = hidden;
      el(id).hidden = hidden;
    }
    el("campaignScope").textContent = scopeNames[draft.scope] + " · 审阅草案";
    el("confirmDraft").textContent = "确认生成 · " + costs[draft.scope] + " 积分";
  }
  function busy(value) {
    running = value;
    el("makeDraft").disabled = value;
    el("confirmDraft").disabled = value;
    select.disabled = value;
  }
  async function list(id) {
    const marker = generation;
    const campaigns = await api("/campaigns");
    if (marker !== generation) return false;
    select.replaceChildren(new Option("新建一套素材",""));
    campaigns.forEach(c => select.add(new Option(c.brief.slice(0,40), c.id)));
    select.value = campaigns.some(c=>c.id===id) ? id : "";
    selected = select.value;
    return true;
  }
  async function show(openDraft = true, draftId = null) {
    const marker = ++generation;
    const id = selected;
    if (openDraft) {edit(null); waiting=false; el("campaignAssets").replaceChildren();}
    brief.maxLength = id ? 500 : 1000;
    el("briefLabel").textContent = id ? "修改要求" : "活动需求";
    brief.placeholder = id ? "例如：海报保留，配音再短一点。" : "例如：校园读书会周五晚七点招新，生成暖色竖版海报和十秒配音。";
    if (!id) return;
    const data = await api("/campaigns/" + id);
    if (marker !== generation || token !== session) return;
    const latest = data.drafts.find(d=>d.revision!=null);
    const pending = data.drafts.find(d=>d.revision==null && d.baseRevision===data.campaign.revision && (!draftId || d.id===draftId));
    const assets = el("campaignAssets");
    assets.replaceChildren(node("h3", data.campaign.brief));
    for (const [kind,workId] of [["IMAGE",data.currentImage],["AUDIO",data.currentAudio]]) {
      if (workId) assets.append(action(kind==="IMAGE"?"查看当前海报":"试听当前配音",
        ()=>viewWork({id:workId,kind,prompt:data.campaign.brief}),"action outline"));
    }
    waiting = false;
    if (latest) {
      const updates = [];
      for (const [name,state] of [["海报",latest.imageStatus],["配音",latest.audioStatus]]) {
        if (state) updates.push(name+" "+statuses[state]);
        if (state==="RUNNING" || state==="QUEUED") waiting=true;
      }
      assets.append(node("p","第 " + latest.revision + " 版 · " + updates.join(" / ")));
      if (updates.some(t=>t.includes(statuses.FAILED))) assets.append(node("p","失败项已退点，可继续打开上次成功的作品。"));
    }
    if (openDraft) edit(pending || null);
  }
  async function sync() {
    if (!token) {
      if (session !== null) {
        generation++; session=null; selected=""; waiting=false; busy(false); edit(null);
        select.replaceChildren(new Option("新建一套素材","")); brief.value=""; el("campaignAssets").replaceChildren();
        status("登录后可创建宣传素材。");
      }
      return;
    }
    if (!userId) return;
    if (session !== token) {
      generation++; session=token;
      try {if (await list(sessionStorage.getItem(key()))) await show();}
      catch (e) { session=null; status(e.message); }
    } else if (waiting && !running && !document.hidden) await show(false);
  }
  select.onchange = async () => {
    selected=select.value; sessionStorage.setItem(key(),selected);
    brief.value=""; status("先审阅草案，确认生成时扣积分。");
    try {await show();} catch (e) {status(e.message);}
  };
  el("makeDraft").onclick = async () => {
    if (!requireLogin() || running) return;
    const text=brief.value.trim();
    if (!text) {status("请填写活动需求或修改要求。");brief.focus();return;}
    const origin=token;
    busy(true); status("正在整理画面与配音稿…");
    try {
      const saved=await api("/campaigns/drafts","POST",selected?{campaignId:selected,instruction:text}:{brief:text});
      if (origin!==token) return;
      if (await list(saved.campaignId)) {
        sessionStorage.setItem(key(),selected); brief.value=""; await show(true,saved.draftId);
        status("草案已保存，请核对活动信息和生成范围。");
      }
    } catch(e) {status(e.message);} finally {busy(false);}
  };
  form.onsubmit = async event => {
    event.preventDefault();
    if (!active || running || !requireLogin()) return;
    busy(true);
    const plan={title:el("posterTitle").value,details:el("posterDetails").value,imagePrompt:el("imagePrompt").value,
                aspect:el("posterAspect").value,script:el("voiceScript").value};
    try {
      const params = new URLSearchParams();
      if (active.scope !== "AUDIO" && el("campaignImageModel").value) params.set("imageModel", el("campaignImageModel").value);
      if (active.scope !== "IMAGE" && el("campaignAudioModel").value) params.set("audioModel", el("campaignAudioModel").value);
      await api("/campaigns/"+selected+"/drafts/"+active.id+"/confirm?" + params,"POST",plan);
      await show(); status("已提交，可在此查看生成进度。"); await refresh();
    } catch(e) {status(e.message);} finally {busy(false);}
  };
  document.addEventListener("campaign-session",()=>sync().catch(e=>status(e.message)));
  sync().catch(e=>status(e.message));
})();
