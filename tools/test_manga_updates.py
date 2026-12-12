import json
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

from manga_updates import build, encode, sha


class MangaUpdatesTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.ocr = self.root / "source"
        self.pack = self.root / "pack"
        self.edits = self.root / "edits"
        lines = ["花", "鳥", "風"]
        self.ocr.write_bytes(encode({"pages": [{"img_width": 300, "img_height": 400,
                              "blocks": [{"lines": [s]} for s in lines]}]}))
        entries = {f"p0b{i}": dict(text=s, hash=sha(s.encode())[:16],
                                    translation="English", explanation="Notes") for i, s in enumerate(lines)}
        self.pack.write_bytes(encode(dict(syncId="test", version=1, entries=entries)))
        self.one = self.root / "one"
        self.two = self.root / "two"

    def make(self, edits, dest=None, previous=(), only=None):
        self.edits.write_bytes(encode(edits))
        return build("test", self.ocr, self.pack if only != "mokuro" else None,
                     self.edits, dest or self.one, previous, only)

    def test_pages_and_blocks_with_no_text(self):
        doc = json.loads(self.ocr.read_bytes())
        doc["pages"].extend([{"img_path": "blank.jpg"}, {"blocks": [{"box": [1, 2, 3, 4]}]}])
        self.ocr.write_bytes(encode(doc))
        self.make({"p2b0": {"lines": ["虹"], "translation": "Rainbow", "explanation": "Notes"}})
        patches = json.loads((self.one / "translations.json").read_bytes())
        self.assertEqual({"p2b0"}, set(patches["entries"]))

    def test_sparse_rebinding_does_not_renumber(self):
        original = self.ocr.read_bytes(), self.pack.read_bytes()
        result = self.make({"p0b0": {"lines": ["花火", "！"]}, "p0b1": {"lines": []}})
        for kind, base in zip(("mokuro", "translations"), original):
            item = result["patches"][kind]
            self.assertEqual(f"books/test/updates/{kind}/{sha(base)}/00000001", item["key"])
            data = (self.one / (kind + ".json")).read_bytes()
            self.assertEqual(item["sha256"], sha(data))
            self.assertEqual(item["bytes"], len(data))
        delta = json.loads((self.one / "translations.json").read_bytes())["entries"]
        self.assertEqual(set(delta), {"p0b0", "p0b1"})
        self.assertIsNone(delta["p0b1"])
        self.assertEqual(delta["p0b0"]["hash"], sha("花火\n！".encode())[:16])
        self.assertEqual(original, (self.ocr.read_bytes(), self.pack.read_bytes()))

    def test_independent_revisions_allow_translation_catchup_after_ocr(self):
        self.make({"p0b0": {"lines": ["花火"]}}, only="mokuro")
        self.assertFalse((self.one / "translations.json").exists())
        self.make({"p0b0": {"translation": "Fireworks"}}, self.two, [self.one], only="translations")
        self.assertFalse((self.two / "mokuro.json").exists())
        delta = json.loads((self.two / "translations.json").read_bytes())
        self.assertEqual(delta["revision"], 1)
        self.assertEqual(delta["entries"]["p0b0"]["text"], "花火")
        third = self.root / "three"
        self.make({"p0b2": {"translation": "Wind"}}, third, [self.one, self.two])
        delta = json.loads((third / "translations.json").read_bytes())
        self.assertEqual(delta["revision"], 2)
        self.assertEqual(delta["previousSha256"], sha((self.two / "translations.json").read_bytes()))
        self.assertEqual(set(delta["entries"]), {"p0b2"})
        with self.assertRaises(ValueError):
            self.make({"p0b0": {"translation": "Other"}}, self.root / "four", [third])

    def test_geometry_is_independent_and_survives_later_text_edit(self):
        self.make({"p0b2": {"box": [4, 8, 30, 50], "vertical": True}})
        self.assertFalse((self.one / "translations.json").exists())
        self.make({"p0b2": {"lines": ["風車"]}}, self.two, [self.one])
        block = json.loads((self.two / "mokuro.json").read_bytes())["ocr"]["p0b2"]
        self.assertEqual(block, {"lines": ["風車"], "box": [4, 8, 30, 50], "vertical": True})

    def test_rejects_invalid_edits_and_refuses_overwrite(self):
        for edits in [{"p1b1": {"lines": []}}, {"p0b1": {"lines": [" "]}},
                      {"p0b1": {"img_path": "x"}}, {"p0b1": {"fontSize": 0}},
                      {"p0b1": {"box": [-1, 4, 5, 6]}}, {"p0b1": {"translation": ""}},
                      {"p0b0": {"lines": [], "translation": "Hello"}}, {}]:
            with self.subTest(edits=edits), self.assertRaises(ValueError):
                self.make(edits)
        self.assertFalse(self.one.exists())
        self.make({"p0b1": {"lines": []}})
        with self.assertRaises(ValueError):
            self.make({"p0b0": {"lines": []}})

    def test_stale_or_incomplete_base_pack_rejected(self):
        original = json.loads(self.pack.read_bytes())
        for field in ("text", "hash"):
            bad = json.loads(encode(original))
            bad["entries"]["p0b1"][field] = "bad"
            self.pack.write_bytes(encode(bad))
            with self.assertRaises(ValueError):
                self.make({"p0b0": {"translation": "A flower"}})
        del original["entries"]["p0b1"]
        self.pack.write_bytes(encode(original))
        with self.assertRaises(ValueError):
            self.make({"p0b1": {"translation": "Bird"}})

    def test_duplicate_keys_never_silently_drop_corrections(self):
        self.edits.write_bytes(b'{"p0b0":{"translation":"First"},"p0b0":{"translation":"Last"}}')
        with self.assertRaisesRegex(ValueError, "Duplicate JSON key"):
            build("test", self.ocr, self.pack, self.edits, self.one)
        self.assertFalse(self.one.exists())

    def test_combined_limit_includes_prior_revisions(self):
        self.make({"p0b1": {"translation": "A" * 1000}})
        with patch("manga_updates.MAX_INSTALLED_BYTES", 2000), self.assertRaisesRegex(ValueError, "Combined"):
            self.make({"p0b0": {"translation": "B" * 1000}}, self.two, [self.one])
        self.assertFalse(self.two.exists())

    def test_rejects_modified_previous_bytes(self):
        self.make({"p0b1": {"lines": []}})
        with (self.one / "mokuro.json").open("ab") as file:
            file.write(b" ")
        with self.assertRaises(ValueError):
            self.make({"p0b0": {"translation": "Flower"}}, self.two, [self.one])


if __name__ == "__main__":
    unittest.main()
