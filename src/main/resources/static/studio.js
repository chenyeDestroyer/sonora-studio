"use strict";

const el = id => document.getElementById(id);
const defaults = {IMAGE: {aspect: "1:1", steps: 2}, AUDIO: {speed: 1}};
const kindNames = {IMAGE: "图片", AUDIO: "配音"};
const statuses = {
  PROCESSING: "建单中", PENDING_PAYMENT: "待支付", PAID: "已支付", CLOSED: "已关闭",
  REJECTED: "未受理", QUEUED: "排队中", RUNNING: "生成中", SUCCEEDED: "已完成", FAILED: "生成失败",
  REFUNDED: "已退款",};
const reasons = {
  SOLD_OUT: "创作包已售罄", ALREADY_JOINED: "此账号已参与", NOT_STARTED: "活动尚未开始",
  ENDED: "活动已结束", DELIVERY_TIMEOUT: "建单超时"
};
let token = sessionStorage.getItem("sonora-token") || "";
let userId = null;
let noticeTimer;
let refreshNumber = 0;
let presetList = [];
let apiModels = {IMAGE: [], AUDIO: []};
let packNames = new Map();
let worksSignature = null;
let orderSignature = null;

function node(tag, text, className) {
  const element = document.createElement(tag);
  if (text !== undefined) element.textContent = text;
  if (className) element.className = className;
  return element;
}
function notice(message) {
  el("notice").textContent = message;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => el("notice").textContent = "", 4800);
}
function action(label, run, className) {
  const button = node("button", label, className);
  button.type = "button";
  button.onclick = async () => {
    button.disabled = true;
    try { await run(); } catch (error) { notice(error.message); }
    finally { button.disabled = false; }
  };
  return button;
}
function fromStorage(key, fallback) {
  try { return JSON.parse(sessionStorage.getItem(key)) ?? fallback; }
  catch { return fallback; }
}
function openAuth() {
  el("authError").textContent = "";
  if (!el("dialog").open) el("dialog").showModal();
}
function requireLogin() {
  if (token) return true;
  openAuth();
  return false;
}
function forgetSession() {
  Object.keys(sessionStorage).filter(key => key.startsWith("sonora-")).forEach(key => sessionStorage.removeItem(key));
  token = "";
  userId = null;
}
async function api(path, method = "GET", body) {
  const requestToken = token;
  const headers = requestToken ? {Authorization: "Bearer " + requestToken} : {};
  if (body !== undefined) headers["Content-Type"] = "application/json";
  let response;
  try {
    response = await fetch("/api" + path, {method, headers, body: JSON.stringify(body)});
  } catch { throw Error("网络连接失败，请稍后重试"); }
  const data = await response.json().catch(() => null);
  if (!response.ok) {
    if (response.status === 401 && requestToken && token === requestToken && !path.startsWith("/auth/")) {
      const draft = sessionStorage.getItem("sonora-editor");
      const pendingKey = userId && "sonora-pending:" + userId;
      const pending = pendingKey && sessionStorage.getItem(pendingKey);
      forgetSession();
      if (draft) sessionStorage.setItem("sonora-editor", draft);
      if (pending) sessionStorage.setItem(pendingKey, pending);
      showGuest();
    }
    const fallbacks = {400:"请检查输入的内容",401:"请重新登录",402:"积分不足，请先前往积分与订单领取创作包",409:"请求发生冲突",429:"请求过于频繁，请稍后重试"};
    const serverMessage = /[\u3400-\u9fff]/.test(data?.message || "") ? data.message : "";
    const message = reasons[data?.reason] || serverMessage || statuses[data?.status] || fallbacks[response.status] || "请求失败，请稍后重试";
    const error = Error(message);
    error.code = response.status;
    throw error;
  }
  return data;
}

// One editable draft per medium. The pending submission ledger is separate from these drafts.
const saved = fromStorage("sonora-editor", {});
let activeKind = saved.activeKind === "AUDIO" ? "AUDIO" : "IMAGE";
const drafts = {};
for (const kind of Object.keys(defaults)) {
  const previous = saved[kind] || {};
  drafts[kind] = {
    prompt: typeof previous.prompt === "string" ? previous.prompt : "",
    options: {...defaults[kind], ...previous.options},
    source: typeof previous.source === "string" ? previous.source : ""
  };
}
function saveDrafts() {
  sessionStorage.setItem("sonora-editor", JSON.stringify({activeKind, ...drafts}));
}
function currentOptions() {
  const options = activeKind === "IMAGE"
    ? {aspect: el("aspect").value, steps: Number(el("steps").value)}
    : {speed: Number(el("speed").value)};
  const model = el("workModel").value;
  if (model) {
    options.model = model;
    delete options.steps;
  } else if (el("seed").value !== "") options.seed = Number(el("seed").value);
  return options;
}
function toggleLocalFields() {
  const remote = Boolean(el("workModel").value);
  el("steps").closest("label").hidden = remote;
  el("steps").disabled = remote || activeKind !== "IMAGE";
  el("seed").disabled = remote;
  el("seed").hidden = remote;
  document.querySelector('label[for="seed"]').hidden = remote;
}
function updateCount() {
  el("count").textContent = [...el("prompt").value].length + " / " + el("prompt").maxLength;
}
function recordDraft() {
  drafts[activeKind].prompt = el("prompt").value;
  drafts[activeKind].options = currentOptions();
  el("prompt").setCustomValidity("");
  updateCount();
  saveDrafts();
}
function renderEditor() {
  const image = activeKind === "IMAGE";
  const draft = drafts[activeKind];
  const prompt = el("prompt");
  const selector = el("workModel");
  selector.replaceChildren(new Option(image ? "SD-Turbo（本地）" : "CosyVoice2（本地）", ""));
  for (const model of apiModels[activeKind]) selector.add(new Option(model + "（API）", model));
  selector.value = draft.options.model || "";
  if (draft.options.model && !selector.value) {
    selector.add(new Option(draft.options.model + "（未启用）", draft.options.model));
    selector.value = draft.options.model;
  }
  el("work").elements.kind.value = activeKind;
  el("imageFields").hidden = !image;
  el("audioFields").hidden = image;
  el("aspect").disabled = el("steps").disabled = !image;
  el("speed").disabled = image;
  el("cost").textContent = (image ? 2 : 1) + " 积分";
  el("promptLabel").textContent = image ? "画面描述" : "朗读文本";
  prompt.placeholder = image ? "描述主体、光线和构图，可使用英文提示词…" : "输入要朗读的中文文本…";
  prompt.maxLength = image ? 1000 : 500;
  prompt.value = draft.prompt;
  prompt.setCustomValidity("");
  if (image) {
    el("aspect").value = draft.options.aspect;
    el("steps").value = draft.options.steps ?? 2;
  } else el("speed").value = draft.options.speed;
  el("seed").value = draft.options.seed ?? "";
  toggleLocalFields();
  el("draftSource").textContent = draft.source ? "参考 · " + draft.source : "";
  updateCount();
}
for (const radio of el("work").elements.kind) radio.onchange = () => {
  activeKind = radio.value;
  renderEditor();
  saveDrafts();
};
el("workModel").onchange = () => { toggleLocalFields(); recordDraft(); };
for (const id of ["prompt", "aspect", "steps", "speed", "seed"]) {
  el(id).addEventListener("input", recordDraft);
  el(id).addEventListener("change", recordDraft);
}
function remix(item, source) {
  activeKind = item.kind;
  drafts[activeKind] = {prompt: item.prompt, options: {...defaults[activeKind], ...item.options}, source};
  stopPreview();
  renderEditor();
  saveDrafts();
  location.hash = "composer";
  el("composer").scrollIntoView({block:"start"});
  el("prompt").focus({preventScroll:true});
}
el("work").onsubmit = async event => {
  event.preventDefault();
  const prompt = el("prompt").value.trim();
  if (!prompt) {
    el("prompt").setCustomValidity(activeKind === "IMAGE" ? "请输入画面描述" : "请输入朗读文本");
    el("prompt").reportValidity();
    return;
  }
  if (!requireLogin()) return;
  const button = el("work").querySelector("[type=submit]");
  if (button.disabled) return;
  button.disabled = true;
  try {
    const kind = activeKind;
    const options = currentOptions();
    if (userId === null) userId = (await api("/me")).userId;
    const key = "sonora-pending:" + userId;
    const pending = fromStorage(key, {});
    const signature = JSON.stringify([kind, prompt, options]);
    const requestId = pending[signature] || crypto.randomUUID();
    pending[signature] = requestId;
    sessionStorage.setItem(key, JSON.stringify(pending));
    await api("/works", "POST", {kind, prompt, options, requestId});
    delete pending[signature];
    sessionStorage.setItem(key, JSON.stringify(pending));
    notice("作品已提交，可在“我的作品”查看进度");
    await refresh();
  } catch (error) { notice(error.message); }
  finally { button.disabled = false; }
};

// A single audio element keeps the gallery's playback controls in sync.
const previewAudio = node("audio");
previewAudio.preload = "none";
previewAudio.hidden = true;
document.body.append(previewAudio);
let playingButton = null;
function stopPreview() {
  previewAudio.pause();
  if (playingButton) {
    playingButton.textContent = "▶ 试听";
    playingButton.setAttribute("aria-pressed", "false");
  }
  playingButton = null;
}
previewAudio.onended = stopPreview;
previewAudio.onerror = () => {
  if (playingButton) { stopPreview(); notice("试听暂时无法加载，请稍后重试"); }
};
async function togglePreview(item, button) {
  const wasPlaying = playingButton === button;
  stopPreview();
  if (wasPlaying) return;
  playingButton = button;
  previewAudio.src = item.sample;
  button.textContent = "Ⅱ 停止试听";
  button.setAttribute("aria-pressed", "true");
  try { await previewAudio.play(); }
  catch {
    if (playingButton === button) { stopPreview(); notice("试听暂时无法播放，请稍后重试"); }
  }
}
function renderGallery(filter = "all") {
  stopPreview();
  el("filters").querySelectorAll("button").forEach(button =>
    button.setAttribute("aria-pressed", String(button.dataset.filter === filter))
  );
  const cards = presetList.filter(item => filter === "all" || item.kind === filter).map(item => {
    const card = node("article", undefined, "preset");
    card.dataset.preset = item.id;
    card.dataset.kind = item.kind;
    const thumb = node("div", undefined, "thumb");
    const img = node("img");
    img.src = item.cover;
    img.alt = "";
    img.decoding = "async";
    const type = node("span", kindNames[item.kind], "card-type");
    thumb.append(img, type);
    if (item.sample) {
      const preview = node("button", "▶ 试听", "preview-btn");
      preview.type = "button";
      preview.dataset.preview = item.id;
      preview.setAttribute("aria-label", "试听《" + item.title + "》");
      preview.setAttribute("aria-pressed", "false");
      preview.onclick = () => togglePreview(item, preview);
      thumb.append(preview);
    }
    const body = node("div", undefined, "card-foot");
    const info = node("div");
    const title = node("h3", item.title);
    title.id = "preset-" + item.id;
    card.setAttribute("aria-labelledby", title.id);
    info.append(title, node("p", item.description));
    const apply = action("做同款", () => remix(item, item.title), "remix");
    const arrow = node("span", "↗", "arrow");
    arrow.setAttribute("aria-hidden", "true");
    apply.append(arrow);
    apply.dataset.apply = item.id;
    body.append(info, apply);
    card.append(thumb, body);
    return card;
  });
  el("gallery").replaceChildren(...cards);
}
async function loadPresets() {
  try {
    const response = await fetch("/presets.json");
    if (!response.ok) throw Error();
    presetList = await response.json();
    renderGallery();
    const featured = presetList.find(item => item.id === "eclipse");
    if (featured) {
      el("heroTitle").textContent = featured.title;
      el("heroDescription").textContent = featured.description;
      el("heroApply").disabled = false;
      el("heroApply").onclick = () => remix(featured, featured.title);
    }
  } catch {
    el("gallery").replaceChildren(node("span", "模板暂时无法加载"), action("重试", loadPresets, "plain"));
  } finally { el("gallery").setAttribute("aria-busy", "false"); }
}
el("filters").onclick = event => {
  if (event.target.dataset.filter) renderGallery(event.target.dataset.filter);
};

function row(text, control) {
  const container = node("div", undefined, "row");
  container.append(node("span", text));
  if (control) container.append(control);
  return container;
}
let rankingLoading = false;
async function loadBestsellers() {
  if (rankingLoading) return;
  rankingLoading = true;
  const status = el("rankingStatus");
  try {
    const ranking = await api("/activities/bestsellers");
    const rows = ranking.items.map(item => {
      const entry = node("li", item.title);
      entry.append(node("span", item.paidOrders + " 份", "rank-count"));
      return entry;
    });
    el("rankingList").replaceChildren(...rows);
    el("rankingTime").textContent = "统计截至 " + new Date(ranking.asOf).toLocaleString("zh-CN", {hour12:false});
    status.hidden = rows.length > 0;
    status.textContent = rows.length ? "" : "近七天暂无已支付订单";
  } catch {
    status.hidden = false;
    status.textContent = "榜单暂时无法更新，稍后将自动重试";
  } finally {
    rankingLoading = false;
  }
}
async function loadPacks() {
  try {
    const ids = await api("/activities");
    const packs = await Promise.all(ids.slice(0, 10).map(async id => [id, await api("/activities/" + id)]));
    packNames = new Map(packs.map(([id, pack]) => [String(id), pack.title]));
    orderSignature = null;
    const rows = packs.map(([id, pack]) => row(pack.title + " · " + pack.credits + " 积分", action("抢购", async () => {
      if (!requireLogin()) return;
      if (userId === null) userId = (await api("/me")).userId;
      const key = "sonora-purchase:" + userId + ":" + id;
      const requestId = sessionStorage.getItem(key) || crypto.randomUUID();
      sessionStorage.setItem(key, requestId);
      try {
        const order = await api("/activities/" + id + "/orders", "POST", {requestId});
        notice(reasons[order.reason] || statuses[order.status] || "已提交");
        await refresh();
      } catch (error) {
        if (error.code === 409) sessionStorage.removeItem(key);
        throw error;
      }
    })));
    el("packs").replaceChildren(...(rows.length ? rows : ["暂无活动"]));
  } catch {
    el("packs").replaceChildren(row("活动暂时无法加载", action("重试", loadPacks)));
  }
}
function refundBlockedReason(order, balance, hasActiveWork, now) {
  if (!order.refundUntil) return "这张订单没有记录退款期限";
  if (Date.parse(order.refundUntil) <= now) return "退款期已结束";
  if (hasActiveWork) return "还有作品在排队或生成";
  if (balance < order.credits) return `需要 ${order.credits} 点，当前只有 ${balance} 点`;
  return "";
}

function renderOrders(orders, balance, works) {
  const hasActiveWork = works.some(
      work => work.status === "QUEUED" || work.status === "RUNNING"
  );
  const now = Date.now();
  const blocks = orders.map(order => order.status === "PAID"
      ? refundBlockedReason(order, balance, hasActiveWork, now)
      : "");

  // 页面会定时刷新。余额、作品状态或退款时限变化时，按钮也要更新。
  const signature = JSON.stringify([orders, blocks]);
  if (signature === orderSignature) return;
  orderSignature = signature;

  const host = el("orders");
  const openIds = new Set(
      [...host.querySelectorAll("details[open]")].map(item => item.dataset.orderId)
  );
  const formatTime = value => value
      ? new Date(value).toLocaleString("zh-CN", {hour12: false})
      : "—";

  const rows = orders.map((order, index) => {
    const path = "/orders/" + encodeURIComponent(order.requestId);
    const title = packNames.get(String(order.activityId)) || "创作包 " + order.activityId;
    const status = reasons[order.reason] || statuses[order.status] || order.status;

    const details = node("details");
    details.dataset.orderId = order.requestId;
    details.open = openIds.has(order.requestId);
    details.append(
        node("summary", `${title} · ${status} · 查看详情`),
        node("p", `订单号：${order.requestId}`),
        node("p", `本单积分：${order.credits ?? "—"}`),
        node("p", `付款截止：${formatTime(order.expiresAt)}`),
        node("p", `支付时间：${formatTime(order.paidAt)}`),
        node("p", `退款截止：${formatTime(order.refundUntil)}`),
        node("p", `退款时间：${formatTime(order.refundedAt)}`)
    );

    if (order.status === "PENDING_PAYMENT") {
      details.append(action("模拟支付", async () => {
        await api(path + "/pay", "POST");
        notice("支付成功");
        await refresh();
      }));
    }

    if (order.status === "PAID") {
      const blocked = blocks[index];
      const refund = action("申请退款", async () => {
        if (!window.confirm(`确认退回这个创作包，并从钱包扣回 ${order.credits} 点积分？`)) {
          return;
        }
        await api(path + "/refund", "POST");
        notice(`退款成功，已扣回 ${order.credits} 点积分`);
        await refresh();
      });
      refund.disabled = Boolean(blocked);
      details.append(refund);
      if (blocked) details.append(node("p", `暂不可退：${blocked}`));
    }

    return details;
  });

  host.replaceChildren(...(rows.length ? rows : ["暂无订单"]));
}
async function viewWork(work) {
  const result = await fetch("/api/works/" + encodeURIComponent(work.id) + "/file", {
    headers:{Authorization:"Bearer " + token}
  });
  if (!result.ok) throw Error("暂时无法打开此作品，请刷新后重试");
  const url = URL.createObjectURL(await result.blob());
  const image = work.kind === "IMAGE";
  const dialog = node("dialog");
  dialog.id = "previewDialog";
  dialog.setAttribute("aria-label", "作品预览");
  const media = node(image ? "img" : "audio", undefined, "workpreview");
  media.src = url;
  if (image) media.alt = work.prompt;
  else { media.controls = true; media.setAttribute("aria-label", "配音作品"); }
  const link = node("a", "下载文件", "action primary");
  link.href = url;
  link.download = work.id + (image ? ".png" : ".wav");
  const links = node("div", undefined, "actions");
  links.append(link, action("关闭", () => dialog.close(), "action outline"));
  dialog.append(media, links);
  dialog.onclose = () => { URL.revokeObjectURL(url); dialog.remove(); };
  document.body.append(dialog);
  stopPreview();
  dialog.showModal();
}
function renderWorks(works) {
  const signature = JSON.stringify(works);
  if (signature === worksSignature) return;
  worksSignature = signature;
  const rows = works.map(work => {
    const container = node("article", undefined, "work-row");
    container.dataset.workId = work.id;
    const options = {...defaults[work.kind], ...work.options};
    const settings = work.kind === "IMAGE"
      ? options.aspect + (options.model ? "" : " · " + options.steps + " 步")
      : Number(options.speed).toFixed(1) + " 倍语速";
    const seed = options.seed == null ? "随机种子" : "种子 " + options.seed;
    const meta = [kindNames[work.kind], statuses[work.status] || "状态待更新", settings, options.model || seed].join(" · ");
    const controls = node("div", undefined, "work-actions");
    if (work.status === "SUCCEEDED") controls.append(action("打开作品", () => viewWork(work)));
    controls.append(action("做同款", () => remix(work, "我的作品")));
    container.append(node("p", work.prompt, "work-prompt"), node("p", meta, "work-meta"), controls);
    return container;
  });
  el("works").replaceChildren(...(rows.length ? rows : ["暂无作品"]));
}
function showGuest() {
  document.dispatchEvent(new Event("campaign-session"));
  worksSignature = orderSignature = null;
  el("profile").textContent = "访客";
  el("account").textContent = "登录 / 注册";
  el("orders").textContent = "登录后可查看和支付订单。";
  el("works").textContent = "登录后可查看生成进度和作品。";
}
async function refresh() {
  if (!token) return;
  const revision = ++refreshNumber;
  const session = token;
  const [me, orders, works] = await Promise.all([api("/me"), api("/orders"), api("/works")]);
  if (session !== token || revision !== refreshNumber) return;
  const changedAccount = userId !== me.userId;
  userId = me.userId;
  document.dispatchEvent(new CustomEvent("campaign-session", {detail: {changedAccount}}));
  el("profile").textContent = "账户 " + userId + " · " + me.credits + " 积分";
  el("account").textContent = "退出";
  renderOrders(orders, me.credits, works);
  renderWorks(works);
}
el("account").onclick = async () => {
  if (!token) { openAuth(); return; }
  el("account").disabled = true;
  try {
    await api("/auth/logout", "POST");
  } catch (error) {
    if (error.code !== 401) {
      notice(error.message);
      el("account").disabled = false;
      return;
    }
  }
  forgetSession();
  location.reload();
};
el("dismiss").onclick = () => el("dialog").close();
el("auth").onsubmit = async event => {
  event.preventDefault();
  const buttons = [...el("auth").querySelectorAll("button[value]")];
  if (buttons.some(button => button.disabled)) return;
  const mode = event.submitter?.value || "login";
  buttons.forEach(button => button.disabled = true);
  try {
    const session = await api("/auth/" + mode, "POST", {username: el("username").value, password: el("password").value});
    token = session.token;
    userId = session.userId;
    sessionStorage.setItem("sonora-token", token);
    el("password").value = "";
    el("authError").textContent = "";
    el("dialog").close();
    await refresh();
  } catch (error) {
    el("authError").textContent = error.message;
    if (!el("dialog").open) notice(error.message);
  } finally { buttons.forEach(button => button.disabled = false); }
};
el("refresh").onclick = () => { if (requireLogin()) refresh().catch(error => notice(error.message)); };
const navigation = [...document.querySelectorAll("nav a")];
let scrollFrame = false;
function highlightNav() {
  const offset = document.querySelector(".topbar").offsetHeight + 35;
  let selected = navigation[0];
  for (const link of navigation) {
    if (el(link.hash.slice(1)).getBoundingClientRect().top <= offset) selected = link;
  }
  if (innerHeight + scrollY >= document.documentElement.scrollHeight - 2) selected = navigation.at(-1);
  for (const link of navigation) {
    if (link === selected) link.setAttribute("aria-current", "location");
    else link.removeAttribute("aria-current");
  }
  scrollFrame = false;
}
window.addEventListener("scroll", () => {
  if (!scrollFrame) { scrollFrame = true; requestAnimationFrame(highlightNav); }
}, {passive:true});
renderEditor();
api("/works/models").then(models => { apiModels = models;
  for (const [kind,id] of [["IMAGE","campaignImageModel"],["AUDIO","campaignAudioModel"]]) {
    for (const name of models[kind]) el(id).add(new Option(name + "（API）", name));
  }
  renderEditor(); }).catch(error => notice(error.message));
highlightNav();
loadPresets();
loadPacks();
loadBestsellers();
setInterval(() => { if (!document.hidden) loadBestsellers(); }, 60000);
document.addEventListener("visibilitychange", () => { if (!document.hidden) loadBestsellers(); });
refresh().catch(error => notice(error.message));
setInterval(() => { if (token && !document.hidden) refresh().catch(() => {}); }, 5000);
