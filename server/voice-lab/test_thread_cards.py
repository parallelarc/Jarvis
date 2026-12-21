import unittest
from thread_cards import card


class ThreadCardsTests(unittest.TestCase):
    def test_nulls_and_malformed_defaults(self) -> None:
        uid = "550e8400-e29b-41d4-a716-446655440000"
        out = card({"id": uid, "name": None, "cwd": None, "updatedAt": -5, "status": None})
        self.assertEqual(out, {"id": uid, "title": "未命名会话", "project": "—", "updatedAt": 0, "busy": False, "selected": False})
        self.assertEqual(card({"id": "opaque_01", "name": "   ", "updatedAt": True, "status": "active"})["updatedAt"], 0)
        self.assertTrue(all(not card({"id": "opaque_01", "status": {"type": s}})["busy"] for s in ("notLoaded", "idle", "systemError")))
        self.assertTrue(card({"id": "opaque_01", "status": {"type": "active"}})["busy"])

    def test_duplicates_by_title_and_selection(self) -> None:
        a = card({"id": "thread_aa11", "name": "Sprint Review", "updatedAt": 100}, selected="thread_bb22")
        b = card({"id": "thread_bb22", "name": "Sprint Review", "updatedAt": 200}, selected="thread_bb22")
        self.assertEqual(a["title"], b["title"])
        self.assertNotEqual(a["id"], b["id"])
        self.assertEqual((a["selected"], b["selected"]), (False, True))

    def test_chinese_emoji_and_utf8_trimming(self) -> None:
        self.assertEqual(card({"id": "id_cn_999", "name": "测" * 33})["title"], "测" * 33)
        out = card({"id": "id_utf8_1", "name": "会话🚀👨‍💻" * 10, "cwd": "/Users/dev/work/" + "项目🚀目录" * 5})
        self.assertTrue(out["title"].endswith("…") and len(out["title"].encode("utf-8")) <= 100)
        self.assertTrue(out["project"].endswith("…") and len(out["project"].encode("utf-8")) <= 45 and "/" not in out["project"])

    def test_invalid_ids(self) -> None:
        for bad in [None, 12345678, "", "short77", "a" * 81, "bad id!!", "../secret", "12345678\n", "会话12345678"]:
            with self.assertRaises(ValueError):
                card({"id": bad})  # type: ignore[dict-item]
        with self.assertRaises(ValueError):
            card(None)  # type: ignore[arg-type]

    def test_injection_controls_and_paths(self) -> None:
        self.assertEqual(card({"id": "ctrl_test1", "name": " \tHello\x00\x07\x1b\x7f\u202e\u2066\n\r  World\u2069  "})["title"], "Hello World")
        self.assertEqual(card({"id": "ctrl_test2", "name": "\x00\u202e\r\n"})["title"], "未命名会话")
        for root_or_home in ["/", "~", "~/", "/Users/alice", "/home/bob/", "/root", "C:\\", "C:\\Users\\eve\\", "\\\\srv\\share"]:
            self.assertEqual(card({"id": "path_root1", "cwd": root_or_home})["project"], "—")
        self.assertEqual(card({"id": "path_win1", "cwd": "C:\\Users\\eve\\repos\\client-ui\\"})["project"], "client-ui")
        self.assertEqual(card({"id": "path_tild", "cwd": "~/code/agent_core"})["project"], "agent_core")

    def test_redaction_of_sensitive_fields(self) -> None:
        raw = {"id": "redact_001", "cwd": "/Users/alice/secret_org/app", "preview": "SECRET", "text": "SECRET", "turns": ["SECRET"], "history": ["SECRET"]}
        out = card(raw)
        self.assertEqual(set(out), {"id", "title", "project", "updatedAt", "busy", "selected"})
        self.assertEqual((out["title"], out["project"]), ("未命名会话", "app"))
        self.assertTrue("SECRET" not in repr(out) and "secret_org" not in repr(out) and "alice" not in repr(out))


if __name__ == "__main__":
    unittest.main()
