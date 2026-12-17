"""Compare two actual qualification APKs; reject mismatch, preserve diagnostic evidence."""
import hashlib
import json
from pathlib import Path
import sys
import zipfile


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read_build(directory):
    manifest = json.loads((directory / "apk-provenance.json").read_text())
    apk = (directory / "qualification-unsigned.apk").read_bytes()
    if manifest["result"] != "PASS" or sha(apk) != manifest["apk"]["sha256"]:
        raise ValueError(f"{directory}: provenance missing or APK hash mismatch")
    with zipfile.ZipFile(directory / "qualification-unsigned.apk") as archive:
        if apk[archive.start_dir - 16:archive.start_dir] == b"APK Sig Block 42":
            raise ValueError("APK contains an APK signing block")
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError("Duplicate APK entries")
        entries = {name: sha(archive.read(name)) for name in names}
        expected = {"arm64-v8a", "armeabi-v7a"}
        if set(manifest["libraries"]) != expected:
            raise ValueError("Missing or unexpected JNI ABI in provenance")
        for abi in expected:
            if entries.get(f"lib/{abi}/librezvan_core.so") != manifest["libraries"][abi]["sha256"]:
                raise ValueError(f"{abi}: APK JNI digest does not match provenance")
        # Reject obvious v1 signatures. The unsigned Gradle output is also required by CI.
        if any(name.upper().startswith("META-INF/") and name.upper().endswith((".RSA", ".DSA", ".EC", ".SF")) for name in names):
            raise ValueError("APK contains a v1 signature")
    return manifest, entries


def main():
    a, b, output = map(Path, sys.argv[1:])
    report = {"schema": 1}
    try:
        ma, ea = read_build(a)
        mb, eb = read_build(b)
        if ma["context"] != mb["context"]:
            raise ValueError("Independent builds did not use identical source/lock context")
        report.update({"context": ma["context"], "apk_a": ma["apk"], "apk_b": mb["apk"],
                       "libraries_a": ma["libraries"], "libraries_b": mb["libraries"],
                       "native_equal": ma["libraries"] == mb["libraries"],
                       "apk_equal": ma["apk"]["sha256"] == mb["apk"]["sha256"],
                       "changed_zip_entries": sorted(name for name in ea.keys() | eb.keys()
                                                     if ea.get(name) != eb.get(name))})
        report["result"] = "IDENTICAL" if report["native_equal"] and report["apk_equal"] else "DIFFERENT"
        code = 0 if report["result"] == "IDENTICAL" else 1
    except Exception as exc:
        report.update({"result": "ERROR", "error": str(exc)})
        code = 2
    output.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    print("P00-T04 independent build comparison:", report["result"])
    return code


if __name__ == "__main__":
    sys.exit(main())
