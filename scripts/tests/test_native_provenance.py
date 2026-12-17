"""Offline characterization of the verifier's positive and negative paths."""
import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest
import warnings
import zipfile

spec = importlib.util.spec_from_file_location(
    "native_provenance", Path(__file__).resolve().parents[1] / "verify_native_provenance.py")
v = importlib.util.module_from_spec(spec)
spec.loader.exec_module(v)


def fixture(abi):
    elf_class, machine = v.ABIS[abi]
    data = bytearray(64)
    data[:7] = b"\x7fELF" + bytes((elf_class, 1, 1))
    struct.pack_into("<HH", data, 16, 3, machine)
    return bytes(data)


class NativeProvenanceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.apk = Path(self.temp.name) / "fixture.apk"
        self.entries = [(f"lib/{abi}/{v.LIB}", fixture(abi)) for abi in v.ABIS]
        self.records = {abi: v.elf_record(fixture(abi), abi) for abi in v.ABIS}

    def write(self, entries):
        with zipfile.ZipFile(self.apk, "w") as archive:
            for name, data in entries:
                archive.writestr(name, data)

    def test_exact_bytes_pass(self):
        self.write(self.entries)
        v.verify_records(self.records, self.records, v.apk_records(self.apk))

    def test_missing_abi_rejected(self):
        self.write(self.entries[:1])
        with self.assertRaisesRegex(ValueError, "Unexpected Rust JNI"):
            v.apk_records(self.apk)

    def test_extra_abi_rejected(self):
        self.write(self.entries + [(f"lib/x86/{v.LIB}", fixture("armeabi-v7a"))])
        with self.assertRaisesRegex(ValueError, "Unexpected Rust JNI"):
            v.apk_records(self.apk)

    def test_duplicate_entry_rejected(self):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            self.write(self.entries + self.entries[:1])
        with self.assertRaisesRegex(ValueError, "Unexpected Rust JNI"):
            v.apk_records(self.apk)

    def test_swapped_abi_rejected(self):
        self.write([(self.entries[0][0], self.entries[1][1]), self.entries[1]])
        with self.assertRaisesRegex(ValueError, "wrong ELF"):
            v.apk_records(self.apk)

    def test_modified_bytes_rejected(self):
        self.write([(self.entries[0][0], self.entries[0][1] + b"changed"), self.entries[1]])
        with self.assertRaisesRegex(ValueError, "APK JNI bytes differ"):
            v.verify_records(self.records, self.records, v.apk_records(self.apk))

    def test_post_snapshot_source_change_rejected(self):
        changed = dict(self.records)
        changed["arm64-v8a"] = v.elf_record(fixture("arm64-v8a") + b"changed", "arm64-v8a")
        with self.assertRaisesRegex(ValueError, "JNI source changed"):
            v.verify_records(self.records, changed, self.records)

    def test_non_elf_rejected(self):
        with self.assertRaisesRegex(ValueError, "not an ELF"):
            v.elf_record(bytes(64), "arm64-v8a")

    def test_wrong_machine_rejected(self):
        data = bytearray(fixture("arm64-v8a"))
        struct.pack_into("<H", data, 18, 40)
        with self.assertRaisesRegex(ValueError, "expected shared object"):
            v.elf_record(data, "arm64-v8a")


if __name__ == "__main__":
    unittest.main()
