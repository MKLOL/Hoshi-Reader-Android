"""Build local, append-only Hoshi manga deltas. Never sends network requests."""
from __future__ import annotations

import argparse
import hashlib
import json
import re
from pathlib import Path

MAX_INSTALLED_BYTES = 16 * 1024**2
ALLOWED = {"lines", "box", "vertical", "fontSize", "translation", "explanation"}
OCR = ALLOWED - {"translation", "explanation"}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


def check(condition, message):
    if not condition:
        raise ValueError(message)


def decode(raw):
    def unique(items):
        obj = {}
        for key, value in items:
            check(key not in obj, f"Duplicate JSON key {key}")
            obj[key] = value
        return obj
    return json.loads(raw, object_pairs_hook=unique)


def text(block):
    return "\n".join(block.get("lines", [])).strip()


def validate_edit(key, edit, page):
    check(isinstance(edit, dict) and edit and not edit.keys() - ALLOWED, f"{key}: unknown edit")
    for name in ("translation", "explanation"):
        if name in edit:
            check(isinstance(edit[name], str) and edit[name].strip(), f"{key}: blank {name}")
    if "lines" in edit:
        lines = edit["lines"]
        check(isinstance(lines, list) and len(lines) <= 256 and
              all(isinstance(line, str) and line.strip() and len(line.encode("utf-16-le")) <= 8192
                  for line in lines), f"{key}: invalid OCR lines")
    if "box" in edit:
        box = edit["box"]
        check(isinstance(box, list) and len(box) == 4 and all(type(n) is int for n in box) and
              0 <= box[0] < box[2] <= page["img_width"] and
              0 <= box[1] < box[3] <= page["img_height"], f"{key}: invalid box")
    if "vertical" in edit:
        check(type(edit["vertical"]) is bool, f"{key}: invalid direction")
    if "fontSize" in edit:
        check(type(edit["fontSize"]) is int and 0 < edit["fontSize"] <= 4096, f"{key}: invalid font size")


def build(book, mokuro, translations, edits, output, previous=(), only=None):
    check(re.fullmatch(r"[A-Za-z0-9_.-]{1,64}", book) and book.strip("."), "Invalid sync ID")
    raw = mokuro.read_bytes()
    pages = decode(raw)["pages"]
    blocks = {f"p{i}b{j}": block for i, page in enumerate(pages) for j, block in enumerate(page.get("blocks", []))}
    addresses = {key: pages[int(key.split("b")[0][1:])] for key in blocks}
    sources = {"mokuro": sha(raw)}
    entries = {}
    pack = {}
    if translations:
        data = translations.read_bytes()
        pack = decode(data)
        check(pack["version"] == 1 and pack["syncId"] == book, "Wrong translation pack")
        entries = dict(pack["entries"])
        sources["translations"] = sha(data)
        check(set(entries) == {k for k, v in blocks.items() if text(v)}, "Base pack coverage mismatch")
        for key, entry in entries.items():
            source = text(blocks[key])
            check(entry["text"] == source and entry["hash"] == sha(source.encode())[:16],
                  f"{key}: stale translation")
    else:
        check(only == "mokuro", "A translation base is required unless using --only mokuro")
    heads = {}
    current_ocr = {}
    current_lessons = {}
    for directory in previous:
        manifest = decode((directory / "manifest.json").read_bytes())
        check(manifest["syncId"] == book, "Wrong prior book")
        for kind, info in manifest["patches"].items():
            if kind not in sources:
                continue
            data = (directory / (kind + ".json")).read_bytes()
            change = decode(data)
            rev, digest = heads.get(kind, (0, None))
            check(sha(data) == info["sha256"] and change["version"] == 1 and change["syncId"] == book
                  and change["kind"] == kind and change["baseSha256"] == sources[kind]
                  and change["revision"] == rev + 1 and change.get("previousSha256") == digest,
                  "Broken previous revision chain")
            if kind == "mokuro":
                current_ocr.update(change["ocr"])
            else:
                current_lessons.update(change["entries"])
                for key, entry in change["entries"].items():
                    if entry is None:
                        entries.pop(key, None)
                    else:
                        entries[key] = entry
            heads[kind] = (rev + 1, sha(data))

    edit_bytes = edits.read_bytes()
    corrections = decode(edit_bytes)
    check(isinstance(corrections, dict) and not corrections.keys() - blocks.keys(), "Unknown block")
    ocr_delta = {}
    for key, values in corrections.items():
        validate_edit(key, values, addresses[key])
        args = {k: v for k, v in values.items() if k in OCR}
        if only == "translations":
            check(not args, f"{key}: unexpected OCR change")
        if only == "mokuro":
            check(args == values, f"{key}: unexpected lesson change")
        if args:
            old = current_ocr.get(key, {})
            effective = {"lines": blocks[key].get("lines", []), **old, **args}
            if effective != {"lines": blocks[key].get("lines", []), **old}:
                ocr_delta[key] = effective
                current_ocr[key] = effective
    lesson_delta = {}
    if only != "mokuro":
        for key, original in blocks.items():
            source = text(current_ocr.get(key, original))
            edit = corrections.get(key, {})
            if not source:
                check(not {"translation", "explanation"} & edit.keys(), f"{key}: removed block has lesson edits")
                if key in entries:
                    lesson_delta[key] = None
                continue
            old = entries.get(key, {})
            new = {"text": source, "hash": sha(source.encode())[:16]}
            for name in ("translation", "explanation"):
                value = edit.get(name, old.get(name))
                check(isinstance(value, str) and value.strip(), f"{key}: missing {name}")
                new[name] = value
            if new != old:
                lesson_delta[key] = new

    manifest = dict(syncId=book, sources=sources, editsSha256=sha(edit_bytes),
                    model=pack.get("model"), promptId=pack.get("promptId"), pages=len(pages), patches={})
    pending = {}
    for kind, field, delta in (("mokuro", "ocr", ocr_delta), ("translations", "entries", lesson_delta)):
        if not delta:
            continue
        rev, digest = heads.get(kind, (0, None))
        check(rev < 99999999, "Revision overflow")
        body = dict(version=1, syncId=book, kind=kind, baseSha256=sources[kind], revision=rev + 1)
        if digest:
            body["previousSha256"] = digest
        body[field] = delta
        data = encode(body)
        check(len(data) <= 4 * 1024**2, "Patch exceeds Android limit")
        # Mirror the combined state Android commits, including the original readings
        # used to distinguish address-preserving corrections from an unrelated re-OCR.
        combined = dict(body)
        combined[field] = current_ocr if kind == "mokuro" else current_lessons | delta
        installed = dict(head=sha(data), combined=combined)
        if kind == "mokuro":
            installed["originals"] = {k: text(blocks[k]) for k in current_ocr}
        check(len(encode(installed)) <= MAX_INSTALLED_BYTES, "Combined update exceeds Android limit")
        pending[kind + ".json"] = data
        key = f"books/{book}/updates/{kind}/{sources[kind]}/{rev+1:08d}"
        manifest["patches"][kind] = dict(key=key, sha256=sha(data), bytes=len(data), changes=len(delta))
    check(pending, "No changes")
    output.mkdir(parents=True, exist_ok=True)
    check(not any(output.iterdir()), "Use an empty output directory for each revision")
    for name, data in pending.items():
        (output / name).write_bytes(data)
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--book", required=True)
    for arg in ("mokuro", "edits", "output"):
        cli.add_argument("--" + arg, type=Path, required=True)
    cli.add_argument("--translations", type=Path)
    cli.add_argument("--only", choices=("mokuro", "translations"))
    cli.add_argument("--previous", type=Path, action="append", default=[], help="Prior directory, oldest first")
    print(json.dumps(build(**vars(cli.parse_args())), indent=2))
