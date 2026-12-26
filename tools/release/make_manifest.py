#!/usr/bin/env python3
"""Генерує manifest.json для OTA (ADR 0001, Р7.2) з готових APK.

    python3 tools/release/make_manifest.py --out manifest.json \
        --channel dev --tag dev-main --version-code 1042 --version-name 0.1.0-dev.42 \
        --git-sha <sha> --repo Lakie/Treadmil \
        --asset app=dist/treadmill-app.apk:io.github.lakie.treadmill

Підпис (окремо, у CI): openssl dgst -sha256 -sign key.pem -out manifest.json.sig manifest.json
— DER-підпис ECDSA P-256, який перевіряє `Signature.getInstance("SHA256withECDSA")` на API 23.
Підписуються саме байти файлу, тож після підпису файл не можна переформатовувати.
"""
import argparse
import hashlib
import json
import os
import sys
from datetime import datetime, timezone

SCHEMA = 1


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_asset(spec: str) -> dict:
    # role=path:packageName
    try:
        role, rest = spec.split("=", 1)
        path, package = rest.rsplit(":", 1)
    except ValueError:
        raise SystemExit(f"--asset '{spec}': очікується role=path:packageName")
    if not os.path.isfile(path):
        raise SystemExit(f"--asset: немає файлу {path}")
    return {
        "role": role,
        "name": os.path.basename(path),
        "packageName": package,
        "size": os.path.getsize(path),
        "sha256": sha256(path),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--channel", required=True, choices=["stable", "dev"])
    ap.add_argument("--tag", required=True)
    ap.add_argument("--version-code", required=True, type=int)
    ap.add_argument("--version-name", required=True)
    ap.add_argument("--git-sha", required=True)
    ap.add_argument("--repo", required=True)
    ap.add_argument("--asset", action="append", required=True)
    ap.add_argument("--min-updater-version", type=int, default=0,
                    help="мінімальний versionCode :updater, здатного поставити цю збірку (0 — будь-який)")
    ap.add_argument("--min-db-version", type=int, default=0)
    ap.add_argument("--notes", default="")
    args = ap.parse_args()

    if args.version_code <= 0:
        raise SystemExit("--version-code має бути > 0")
    manifest = {
        "schema": SCHEMA,
        "channel": args.channel,
        "tag": args.tag,
        "repo": args.repo,
        "versionCode": args.version_code,
        "versionName": args.version_name,
        "gitSha": args.git_sha,
        "builtAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "minUpdaterVersion": args.min_updater_version,
        "minDbVersion": args.min_db_version,
        "assets": [parse_asset(a) for a in args.asset],
        "notes": args.notes,
    }
    with open(args.out, "w", encoding="utf-8", newline="\n") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2, sort_keys=False)
        f.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
