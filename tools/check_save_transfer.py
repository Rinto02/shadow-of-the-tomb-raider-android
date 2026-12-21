#!/usr/bin/env python3
"""save-transfer-v1 source invariants (issue #6): launcher SAF export/import
exists, validation/backup live in SaveTransfer, EN+DE strings present."""
import pathlib
import sys

root = pathlib.Path(__file__).resolve().parent.parent
launcher = (root / "android/app/src/main/java/com/sottr/android/Launcher.java").read_text()
transfer = (root / "android/app/src/main/java/com/sottr/android/SaveTransfer.java").read_text()
en = (root / "android/app/src/main/res/values/strings.xml").read_text()
de = (root / "android/app/src/main/res/values-de/strings.xml").read_text()

checks = [
    ("save-transfer-v1" in launcher and "save-transfer-v1" in transfer, "marker"),
    ("EXPORT_SAVES" in launcher and "IMPORT_SAVES" in launcher, "request codes"),
    ("ACTION_CREATE_DOCUMENT" in launcher and "sottr-saves-" in launcher, "SAF export"),
    ("confirmSaveImport" in launcher, "import confirmation"),
    ("saves-backup-" in transfer, "pre-import backup"),
    ("normalizeEntry" in transfer and '".."' in transfer, "traversal gate"),
    ("MAX_TOTAL_BYTES" in transfer, "size limits"),
    ("btn_export_saves" in en and "btn_export_saves" in de, "EN+DE export string"),
    ("btn_import_saves" in en and "btn_import_saves" in de, "EN+DE import string"),
    ("sec_saves" in launcher, "options section wired"),
]
failed = [name for ok, name in checks if not ok]
for ok, name in checks:
    print(("ok " if ok else "FAIL ") + name)
sys.exit(1 if failed else 0)
