"""Fail closed unless the debug APK includes the exact freshly-built Rust JNI bytes."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40)}
LIB = "librezvan_core.so"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def elf_record(data, abi):
    elf_class, machine = ABIS[abi]
    require(len(data) >= (64 if elf_class == 2 else 52), f"{abi}: truncated ELF header")
    require(data[:4] == b"\x7fELF", f"{abi}: not an ELF file")
    require(data[4:7] == bytes((elf_class, 1, 1)), f"{abi}: wrong ELF class, byte order or version")
    require(struct.unpack_from("<HH", data, 16) == (3, machine),
            f"{abi}: expected shared object with machine {machine}")
    return {"sha256": digest(data), "bytes": len(data), "elf_class": elf_class,
            "elf_machine": machine}


def source_records(root):
    return {abi: elf_record((root / "android/app/src/main/jniLibs" / abi / LIB).read_bytes(), abi)
            for abi in ABIS}


def apk_records(apk):
    with zipfile.ZipFile(apk) as archive:
        expected = {f"lib/{abi}/{LIB}" for abi in ABIS}
        actual = [name for name in archive.namelist() if name.split("/")[-1] == LIB]
        require(len(actual) == len(expected) and set(actual) == expected,
                f"Unexpected Rust JNI APK entries: {actual}")
        return {abi: elf_record(archive.read(f"lib/{abi}/{LIB}"), abi) for abi in ABIS}


def verify_records(before, after, packaged):
    require(set(before) == set(ABIS), "Snapshot has missing or unexpected ABIs")
    for abi in ABIS:
        require(before[abi] == after[abi], f"{abi}: JNI source changed after snapshot")
        require(before[abi] == packaged[abi], f"{abi}: APK JNI bytes differ from fresh source")


def context(root):
    return {
        "commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip(),
        "cargo_lock_sha256": digest((root / "rust/Cargo.lock").read_bytes()),
        "gradle_wrapper_jar_sha256": digest((root / "gradle/wrapper/gradle-wrapper.jar").read_bytes()),
        "gradle_wrapper_properties_sha256": digest((root / "gradle/wrapper/gradle-wrapper.properties").read_bytes()),
    }


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    snap = commands.add_parser("snapshot")
    snap.add_argument("snapshot", type=Path)
    verify = commands.add_parser("verify")
    verify.add_argument("snapshot", type=Path)
    verify.add_argument("apk", type=Path)
    verify.add_argument("output", type=Path)
    args = parser.parse_args()
    current = context(ROOT)
    sources = source_records(ROOT)
    if args.command == "snapshot":
        write_json(args.snapshot, {"schema": 1, "context": current, "libraries": sources})
    else:
        snapshot = json.loads(args.snapshot.read_text(encoding="utf-8"))
        require(snapshot["schema"] == 1 and snapshot["context"] == current,
                "Build source or dependency lock context changed")
        packaged = apk_records(args.apk)
        verify_records(snapshot["libraries"], sources, packaged)
        write_json(args.output, {"schema": 1, "context": current, "libraries": packaged,
                                "apk": {"name": args.apk.name,
                                        "sha256": digest(args.apk.read_bytes()),
                                        "bytes": args.apk.stat().st_size},
                                "result": "PASS"})
        print("P00-T04 JNI provenance PASS — both ABI bytes match fresh source outputs")


if __name__ == "__main__":
    main()
