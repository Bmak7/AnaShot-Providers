"""Build independently loadable Android modules. Signing is opt-in and local."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import time
import zipfile
from sign_catalog import BASE, sign, validate

root = Path(__file__).resolve().parents[1]
sdk = Path(os.environ["ANDROID_HOME"])
classes = root / "providers/build/classes/kotlin/main/adapters"


def package(item, out):
    parts = {item["entry"], *item["shared"]}
    files = sorted(p for p in classes.glob("*.class") if p.stem.split("$")[0] in parts)
    if {p.stem for p in files} < parts or not all((classes / (name + ".class")).exists() for name in parts):
        raise ValueError("Missing classes for " + item["id"])
    with TemporaryDirectory() as folder:
        subprocess.run([sdk / "build-tools/35.0.0/d8", "--release", "--min-api", "24",
                        "--lib", sdk / "platforms/android-35/android.jar",
                        "--classpath", root / "provider-api/build/libs/provider-api.jar",
                        "--output", folder, *files], check=True)
        dex = (Path(folder) / "classes.dex").read_bytes()
        if b"127.0.0.1:18731/" + item["id"].encode() in dex:
            raise ValueError("Local test endpoints cannot be published")
        with zipfile.ZipFile(out, "w") as jar:
            jar.writestr(zipfile.ZipInfo("classes.dex"), dex)


def build(revision, key):
    tag = f"catalog-{revision}"
    output = root / "build" / tag
    output.mkdir(exist_ok=False, parents=True)
    items = []
    for item in json.loads((root / "extensions.json").read_text()):
        path = output / (item["id"] + ".jar")
        package(item, path)
        items.append(dict(id=item["id"], name=item["name"], version=item["version"],
                          api=2, minSdk=24, className="adapters." + item["entry"],
                          url=f"{BASE}{tag}/{path.name}", sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                          revoked=item.get("revoked", False)))
    manifest = dict(schema=1, revision=revision, expiresUtc=int(time.time() * 1000) + 180 * 86400000,
                    providers=items)
    validate(manifest, output)
    payload = json.dumps(manifest, indent=2).encode()
    (output / "manifest.json").write_bytes(payload)
    if key:
        public = subprocess.check_output(["openssl", "pkey", "-in", key, "-pubout", "-outform", "DER"])
        if public != base64.b64decode((root / "catalog.pub").read_text()):
            raise ValueError("Wrong signing key")
        envelope = json.dumps(sign(payload, key)).encode()
        if len(envelope) > 256 * 1024:
            raise ValueError("Catalog too large")
        (output / "providers.json").write_bytes(envelope)
    print(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("revision", type=int)
    parser.add_argument("--key", type=Path)
    args = parser.parse_args()
    build(args.revision, args.key)
