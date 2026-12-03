"""Regression cases for explicit poster layouts and audio-only revisions."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "media"))
from planner import apply_layout_instruction


class CampaignLayoutTest(unittest.TestCase):
    def test_initial(self):
        for brief, expected in [
            ("微光摄影展，地点东馆，周六开幕。请做横幅和中文配音。", "4:3"),
            ("画幅设为1：1", "1:1"),
            ("请做横幅或竖版海报。", "3:4"),
            ("别做横幅。", "3:4"),
            ("标题为“请做横幅”。", "3:4"),
            ("如果场地有横屏，请做横幅。", "3:4"),
            ("请做横幅参考，最终用方形。", "3:4"),
            ("只需整理文案。", "3:4"),
        ]:
            with self.subTest(brief=brief):
                draft = apply_layout_instruction({"brief": brief}, {"scope":"BOTH", "aspect":"3:4"})
                self.assertEqual(draft["aspect"], expected)

    def test_revision_uses_only_current_instruction(self):
        payload = {"brief":"请做横幅", "previous":{"aspect":"4:3"}, "instruction":"请改用方形海报。"}
        self.assertEqual(apply_layout_instruction(payload, {"scope":"IMAGE", "aspect":"4:3"})["aspect"], "1:1")
        payload["instruction"] = "只改配音，文案里提到横幅。"
        self.assertEqual(apply_layout_instruction(payload, {"scope":"AUDIO", "aspect":"3:4"})["aspect"], "4:3")


if __name__ == "__main__":
    unittest.main()
