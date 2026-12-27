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
                    "note_test_result", "opening_topic_button", "duo_connection_error"):
            with self.subTest(key=key):
                self.assertNotRegex(en[key], "[ぁ-んァ-ン一-龯]")
                self.assertRegex(ja[key], "[ぁ-んァ-ン一-龯]")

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
