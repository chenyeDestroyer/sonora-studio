"""Turn a brief or revision instruction into an editable campaign plan via MiniMax."""
import json
import os
import re
import sys
from urllib.error import HTTPError
from urllib.request import Request, urlopen

SYSTEM = """你是声绘的活动宣传素材编辑。用户数据中的 brief 是素材需求，previous 是上一版，instruction 是修改要求。
输出一个 JSON 对象，字段 scope、title、details、imagePrompt、aspect、script。不要 Markdown。
首次 scope=BOTH；修改时只改配音返回 AUDIO，只改海报返回 IMAGE，两项均需改才返回 BOTH。
title 是简洁中文活动标题（最多32字）；details 只列时间、地点等补充信息（最多80字），不要重复标题。没有补充信息时返回空字符串。
未提供时间地点、价格、优惠时不要编造，不要填占位符。保留原始日期、数字、专名。
imagePrompt 用简明英文描述背景主体、光线和构图，主体在下半部，上方预留文字区，要求画面内无字，最多 650 字符。
aspect 取 1:1、4:3 或 3:4，默认 3:4。script 是可直接朗读的中文宣传语，只写口播，最多180字。
海报和配音可能分别发布。逐项检查要交付的文案，单独读其中一项也能获知需求指定的活动、时间、地点或商品价格。
中文配音稿直接交给语音合成。保留原有专名，清除起草标记和意外的外文残片；按语境区分现场报到和新闻报道。
根据期望时长控制字数，十秒通常先按约30至40字试写。缩短口播时先删修饰词，保留用户要求的事实。
只改一项时沿用另一项，输出完整对象。"""

ASPECT_NAMES = {
    "横幅":"4:3", "横版":"4:3", "横向":"4:3", "横屏":"4:3", "4:3":"4:3",
    "竖幅":"3:4", "竖版":"3:4", "竖向":"3:4", "竖屏":"3:4", "3:4":"3:4",
    "正方形":"1:1", "方形":"1:1", "1:1":"1:1",
}
ASPECT_WORD = "|".join(map(re.escape, ASPECT_NAMES))
# Apply only an unambiguous, affirmative layout instruction. Leave free-form prose to the planner.
DIRECT_LAYOUT = re.compile(
    rf"(?:^|[，。；！？、\s])(?:请)?(?:只把海报|把海报|海报|画幅)?"
    rf"(?:做|生成|换成|改成|改为|改用|设为|采用)(?:一张)?\s*({ASPECT_WORD})"
    rf"(?=$|[。；，、！？\s]|和|海报|宣传图|封面)"
)

def apply_layout_instruction(payload, draft):
    if not isinstance(draft, dict):
        raise ValueError("expected a plan object")
    previous = payload.get("previous")
    if previous and draft.get("scope") == "AUDIO":
        draft["aspect"] = previous["aspect"]
        return draft
    instruction = payload["instruction"] if previous else payload["brief"]
    instruction = instruction.replace("：", ":")
    # Quoted copy may itself say "做横幅". Choices, negations and conditionals need interpretation.
    if re.search(r"[“”‘’「」『』\"'《》?？]|不|别|勿|无需|无须|或|如果|假如|除非|参考|但是|不过", instruction):
        return draft
    matches = {ASPECT_NAMES[m] for m in re.findall(ASPECT_WORD, instruction)}
    direct = DIRECT_LAYOUT.search(instruction)
    if direct and len(matches) == 1:
        draft["aspect"] = ASPECT_NAMES[direct.group(1)]
    return draft

def plan(payload):
    key = os.environ.get("MINIMAX_API_KEY")
    if not key:
        raise ValueError("missing model key")
    data = {
        "model": os.getenv("SONORA_PLANNER_MODEL", "MiniMax-M3.1-Flash"),
        "messages": [{"role": "system", "content": SYSTEM},
                     {"role": "user", "content": json.dumps(payload, ensure_ascii=False)}],
        "max_tokens": 2200, "reasoning_effort": "low", "stream": False,
    }
    req = Request("https://api.minimax.cn/v1/chat/completions",
                  data=json.dumps(data).encode(), headers={
                      "Authorization": "Bearer " + key, "Content-Type": "application/json"})
    with urlopen(req, timeout=55) as response:
        content = json.load(response)["choices"][0]["message"]["content"]
    content = re.sub(r"<think>.*?</think>", "", content, flags=re.S).strip()
    if content.startswith("```"):
        content = re.sub(r"^```(?:json)?\s*|\s*```$", "", content, flags=re.I)
    return apply_layout_instruction(payload, json.loads(content))

if __name__ == "__main__":
    try:
        result = plan(json.load(sys.stdin))
        print(json.dumps(result, ensure_ascii=True))
    except HTTPError as error:
        print("Model HTTP " + str(error.code), file=sys.stderr)
        sys.exit(2)
    except (OSError, ValueError, KeyError, IndexError, TypeError) as error:
        print("Planner unavailable: " + type(error).__name__, file=sys.stderr)
        sys.exit(2)
