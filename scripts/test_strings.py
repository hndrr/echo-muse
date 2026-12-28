import unittest
from pathlib import Path
from xml.etree import ElementTree


def strings(folder):
    path = Path(__file__).resolve().parents[1] / "app/src/main/res" / folder / "strings.xml"
    return {s.attrib["name"]: s.text for s in ElementTree.parse(path).findall("string")
            if s.get("translatable") != "false"}


class LocalizedStringsTest(unittest.TestCase):
    def test_fork_strings_are_translated(self):
        en, ja = strings("values"), strings("values-ja")
        self.assertSetEqual(set(en), set(ja))
        for key in ("alarm_sound_choice", "web_call_summary", "note_test_prompt",
                    "note_test_result", "opening_topic_button", "duo_connection_error",
                    "note_test_muted", "web_chat_muted", "web_chat_event_too_large", "web_chat_reply_error",
                    "opening_message_skipped", "opening_greet_pending", "opening_topic_review", "opening_topic_review_first",
                    "opening_topic_save_title", "opening_topic_save_warning", "opening_topic_other_warning",
                    "opening_topic_paused", "opening_topic_enabled", "opening_topic_disabled",
                    "opening_message_too_long", "opening_hide_keyboard"):
            with self.subTest(key=key):
                self.assertNotRegex(en[key], "[ぁ-んァ-ン一-龯]")
                self.assertRegex(ja[key], "[ぁ-んァ-ン一-龯]")

    def test_youtube_setup_notice_player_and_controls_are_localized(self):
        en, ja = strings("values"), strings("values-ja")
        keys = {key for key in en if key.startswith("youtube_")}
        self.assertLessEqual({"youtube_pair", "youtube_add_link", "youtube_maintenance", "youtube_next",
                              "youtube_position", "youtube_paused", "youtube_restricted"}, keys)
        for key in keys - {"youtube_title", "youtube_source", "youtube_link_title"}:
            with self.subTest(key=key):
                self.assertNotRegex(en[key], "[ぁ-んァ-ン一-龯]")
                self.assertRegex(ja[key], "[ぁ-んァ-ン一-龯]")

    def test_web_chat_warnings_distinguish_sending_from_importing(self):
        for folder, history, sent, off in (("values", "history", "already have been sent", "stay off"),
                                           ("values-ja", "履歴", "送信済みの可能性", "オフのまま")):
            with self.subTest(folder=folder):
                text = strings(folder)
                self.assertIn(history, text["web_chat_event_too_large"])
                self.assertIn(sent, text["web_chat_reply_error"])
                self.assertIn(off, text["opening_topic_save_warning"])
                self.assertNotIn(off, text["opening_topic_other_warning"])

    def test_unconfirmed_chat_explains_how_to_retry(self):
        key = "chat_error_create_unconfirmed"
        self.assertIn("same name", strings("values")[key])
        self.assertIn("同じ名前", strings("values-ja")[key])

    def test_call_abort_reasons_are_localized(self):
        en, ja = strings("values"), strings("values-ja")
        for key in ("error_call_connection_changed", "error_call_chat_changed"):
            with self.subTest(key=key):
                self.assertIn("Call canceled", en[key])
                self.assertIn("通話を中止", ja[key])
