# Manga corrections over Book Sync

Android discovers new corrections during the existing sync listing. Tap the bookshelf cloud or choose Settings → Advanced → Book Sync → Sync now. The report names books that received translations or Mokuro changes, including background updates since the last visible report. EPUBs still use full sentence packs. Reopen an active volume to pick up new OCR boxes. Offline lesson lookups refresh while the book is open.

Long-press an installed book and choose **Book info** to check each installed revision and local file date. A base file alone is labeled original. Repeated syncs leave the local date unchanged. File dates can change during a restore, so use the revision number to confirm the patch.

An installed book keeps its original images, _mokuro.json_ and _pretranslations.json_. Sync stores two local correction files excluded from the payload hash and outgoing book ZIP. The original archive and full translation key remain the bootstrap for a new device. A cloud-only volume downloads no corrections until installed. Clients without this feature keep reading their base files.

## Prepare a revision

Start from the exact raw OCR and translation bytes for one sync ID. Keep the source files, review material and generated patches outside version control. Enter only the edited fields at each original zero-based page and block address.

~~~json
{
  "p3b0": {"lines": ["来る"], "translation": "To come", "explanation": "The dictionary form of the verb."},
  "p3b1": {"lines": []},
  "p3b5": {"translation": "Spring."},
  "p5b2": {"box": [20, 31, 60, 110], "vertical": true, "fontSize": 18}
}
~~~

Empty lines suppress a false detection and remove its lesson on a combined update. Other block numbers stay fixed. A box uses integer image coordinates in left, top, right, bottom order. Each OCR record replaces its prior correction. The builder carries earlier geometry forward. Page paths, order, size and images cannot change. A new page or a completely new block requires a new base.

~~~sh
python3 tools/manga_updates.py --book example \
  --mokuro /private/source/mokuro.json \
  --translations /private/source/pretranslations.json \
  --edits /private/review/changes.json --output /private/revisions/first
~~~

Use --only mokuro without --translations for an OCR-only revision. Use --only translations with both sources for lesson corrections. For later changes, supply every preceding output directory in release order using repeated --previous arguments and keep the same raw base files. The builder recalculates affected Japanese text hashes and emits only changed records. Review the English and explanations against the new readings before publication. The builder only writes local files.

## Publish and verify

For each component in manifest.json, use its exact key and the corresponding raw file bytes. The manifest is local. The existing Book Sync KV service supports these keys without a server deployment.

~~~text
books/<syncId>/updates/mokuro/<sha256 of raw mokuro.json>/<8-digit revision>
books/<syncId>/updates/translations/<sha256 of raw pretranslations>/<8-digit revision>
~~~

Check the target library, live source hashes, lesson prompt, metadata and previous revision first. Use an authenticated HTTPS PUT with application/json for each new key. Read the result back and compare the SHA-256 with the manifest. Keep all published revisions immutable. Correct a mistake with another revision. Replacing the legacy full pretranslations key will trigger a full pack download.

Each component starts at 00000001 and chains to the previous raw patch SHA-256. The Android client checks the listed size and digest, book, component, base hash, sequence, prior hash, valid block addresses, box bounds and lesson hashes. A patch is limited to 4 MiB and an installed component to 16 MiB. Each component commits by atomic rename after validation. A gap or failure leaves the last working revision available and the next sync can retry independently.

Run python3 tools/test_manga_updates.py for the builder. Android regression coverage lives in MangaUpdatesTest and MangaPackReportInstrumentedTest.
