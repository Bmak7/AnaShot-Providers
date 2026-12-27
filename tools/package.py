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
        d8 = sdk / "build-tools/35.0.0" / ("d8.bat" if os.name == "nt" else "d8")
        subprocess.run([str(d8), "--release", "--min-api", "24",
                        "--lib", str(sdk / "platforms/android-35/android.jar"),
                        "--classpath", str(root / "provider-api/build/libs/provider-api.jar"),
                        "--output", folder, *(str(f) for f in files)], check=True)
        dex = (Path(folder) / "classes.dex").read_bytes()
        test_paths = {item["id"], item["entry"].lower()}
        if any(b"127.0.0.1:18731/" + path.encode() in dex for path in test_paths):
            raise ValueError("Local test endpoints cannot be published")
        with zipfile.ZipFile(out, "w") as jar:
            info = zipfile.ZipInfo("classes.dex")
            # Keep JAR bytes reproducible across Linux and Windows builders.
            info.create_system = 3
            jar.writestr(info, dex)


def package_jvm(item, out):
    parts = {item["entry"], *item["shared"]}
    files = sorted(p for p in classes.glob("*.class") if p.stem.split("$")[0] in parts)
    if {p.stem for p in files} < parts or not all((classes / (name + ".class")).exists() for name in parts):
        raise ValueError("Missing classes for " + item["id"])
    test_paths = {item["id"], item["entry"].lower()}
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED) as jar:
        for f in files:
            data = f.read_bytes()
            if any(b"127.0.0.1:18731/" + path.encode() in data for path in test_paths):
                raise ValueError("Local test endpoints cannot be published")
            info = zipfile.ZipInfo("adapters/" + f.name)
            info.create_system = 3
            jar.writestr(info, data)


def build(revision, key):
    tag = f"catalog-{revision}"
    output = root / "build" / tag
    output.mkdir(exist_ok=False, parents=True)
    items = []
    for item in json.loads((root / "extensions.json").read_text()):
        path = output / (item["id"] + ".jar")
        jvm_path = output / (item["id"] + "-jvm.jar")
        package(item, path)
        package_jvm(item, jvm_path)
        items.append(dict(id=item["id"], name=item["name"], version=item["version"],
                          api=2, minSdk=24, className="adapters." + item["entry"],
                          url=f"{BASE}{tag}/{path.name}", sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                          jvmUrl=f"{BASE}{tag}/{jvm_path.name}", jvmSha256=hashlib.sha256(jvm_path.read_bytes()).hexdigest(),
                          revoked=item.get("revoked", False)))
    manifest = dict(schema=1, revision=revision, expiresUtc=int(time.time() * 1000) + 180 * 86400000,
                    providers=items)
    validate(manifest, output)
    payload = json.dumps(manifest, indent=2).encode()
    (output / "manifest.json").write_bytes(payload)
    # Ship the exact provider source/build inputs with every binary catalog.
    # Explicit paths exclude local credentials, caches and signing keys.
    source_files = [root / name for name in (
        "README.md", "THIRD_PARTY_NOTICES.md", "extensions.json", "catalog.pub",
        "settings.gradle.kts", "build.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
        "provider-api/build.gradle.kts", "providers/build.gradle.kts",
        "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
        "tools/package.py", "tools/sign_catalog.py")]
    for folder in ("provider-api/src", "providers/src", "licenses"):
        source_files.extend(path for path in (root / folder).rglob("*") if path.is_file())
    with zipfile.ZipFile(output / f"{tag}-source.zip", "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for path in sorted(source_files):
            data = path.read_bytes()
            if any(b"-----BEGIN " + label + b"-----" in data for label in
                   (b"PRIVATE KEY", b"RSA PRIVATE KEY", b"EC PRIVATE KEY", b"OPENSSH PRIVATE KEY")):
                raise ValueError("Private key in source input")
            archive.writestr(path.relative_to(root).as_posix(), data)
    if key:
        public = subprocess.check_output(["openssl", "pkey", "-in", key, "-pubout", "-outform", "DER"])
        if public != base64.b64decode((root / "catalog.pub").read_text()):
            raise ValueError("Wrong signing key")
        envelope = json.dumps(sign(payload, key)).encode()
        if len(envelope) > 256 * 1024:
            raise ValueError("Catalog too large")
        (output / "providers.json").write_bytes(envelope)
    print(output)


def build_jvm_local(output):
    output.mkdir(exist_ok=True, parents=True)
    items = []
    for item in json.loads((root / "extensions.json").read_text()):
        jvm_path = output / (item["id"] + "-jvm.jar")
        package_jvm(item, jvm_path)
        items.append(dict(id=item["id"], name=item["name"], version=item["version"],
                          api=2, className="adapters." + item["entry"],
                          file=jvm_path.name, sha256=hashlib.sha256(jvm_path.read_bytes()).hexdigest(),
                          revoked=item.get("revoked", False)))
    (output / "providers-local.json").write_text(json.dumps(dict(providers=items), indent=2))
    print(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("revision", type=int, nargs="?")
    parser.add_argument("--key", type=Path)
    parser.add_argument("--jvm-local", type=Path, help="Build local JVM provider JARs into this directory")
    args = parser.parse_args()
    if args.jvm_local:
        build_jvm_local(args.jvm_local)
    elif args.revision is not None:
        build(args.revision, args.key)
    else:
        parser.error("Provide a catalog revision or --jvm-local <dir>")
