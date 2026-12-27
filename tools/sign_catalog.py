"""Sign an approved catalog and verify its release assets before publication."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
import zipfile

BASE = "https://github.com/Bmak7/AnaShot-Providers/releases/download/"


def b64(data):
    return base64.b64encode(data).decode("ascii")


def sign(payload, key):
    signature = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", key], input=payload)
    return dict(payload=b64(payload), signature=b64(signature))


def validate(manifest, assets):
    if manifest["schema"] != 1 or manifest["revision"] <= 0:
        raise ValueError("Invalid schema or revision")
    if manifest["expiresUtc"] <= int(time.time() * 1000):
        raise ValueError("Catalog is already expired")
    seen = set()
    if len(manifest["providers"]) > 100:
        raise ValueError("Too many providers")
    for item in manifest["providers"]:
        ident = item["id"]
        if not re.fullmatch("[a-z][a-z0-9_-]{0,47}", ident) or ident in seen:
            raise ValueError(f"Invalid or duplicate provider ID {ident}")
        seen.add(ident)
        if not 1 <= len(item["name"]) <= 80 or item["version"] <= 0 or item["api"] != 2:
            raise ValueError(f"Invalid provider metadata for {ident}")
        if item["minSdk"] < 24 or not isinstance(item["revoked"], bool):
            raise ValueError(f"Invalid platform or revocation for {ident}")
        if not re.fullmatch(r"[a-zA-Z_][a-zA-Z0-9_.]{1,180}", item["className"]):
            raise ValueError(f"Invalid entry point for {ident}")
        if not re.fullmatch("[0-9a-f]{64}", item["sha256"]):
            raise ValueError(f"Invalid digest for {ident}")
        if item["revoked"]:
            continue
        if not re.fullmatch(re.escape(BASE) + r"[\w.-]+/[\w.-]+\.jar", item["url"]):
            raise ValueError(f"Expected versioned GitHub release URL for {ident}")
        jar = assets / item["url"].rsplit("/", 1)[1]
        if jar.stat().st_size > 8 * 1024 * 1024:
            raise ValueError(f"Package too large for {ident}")
        if hashlib.sha256(jar.read_bytes()).hexdigest() != item["sha256"]:
            raise ValueError(f"Digest mismatch for {ident}")
        with zipfile.ZipFile(jar) as package:
            if "classes.dex" not in package.namelist():
                raise ValueError(f"Missing classes.dex for {ident}")
        if "jvmUrl" in item or "jvmSha256" in item:
            if not re.fullmatch("[0-9a-f]{64}", item.get("jvmSha256", "")):
                raise ValueError(f"Invalid JVM digest for {ident}")
            if not re.fullmatch(re.escape(BASE) + r"[\w.-]+/[\w.-]+-jvm\.jar", item.get("jvmUrl", "")):
                raise ValueError(f"Expected versioned GitHub release JVM URL for {ident}")
            jvm_jar = assets / item["jvmUrl"].rsplit("/", 1)[1]
            if jvm_jar.stat().st_size > 8 * 1024 * 1024:
                raise ValueError(f"JVM package too large for {ident}")
            if hashlib.sha256(jvm_jar.read_bytes()).hexdigest() != item["jvmSha256"]:
                raise ValueError(f"JVM digest mismatch for {ident}")
            with zipfile.ZipFile(jvm_jar) as jpkg:
                entry_cls = item["className"].replace(".", "/") + ".class"
                if entry_cls not in jpkg.namelist():
                    raise ValueError(f"Missing {entry_cls} in JVM jar for {ident}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("manifest", "assets", "key", "output"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    payload = args.manifest.read_bytes()
    validate(json.loads(payload), args.assets)
    envelope = json.dumps(sign(payload, args.key)).encode()
    if len(envelope) > 256 * 1024:
        raise ValueError("Catalog exceeds the runtime size limit")
    args.output.write_bytes(envelope)
