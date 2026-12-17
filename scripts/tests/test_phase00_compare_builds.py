import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / "phase00_compare_builds.py"


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def build(self, name, content=b"same", commit="a", signature=False):
        directory = self.root / name
        directory.mkdir()
        apk = directory / "qualification-unsigned.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr(zipfile.ZipInfo("classes.dex"), content)
            for abi in ("arm64-v8a", "armeabi-v7a"):
                archive.writestr(zipfile.ZipInfo(f"lib/{abi}/librezvan_core.so"), abi.encode())
            if signature:
                archive.writestr("META-INF/TEST.RSA", b"fake")
        manifest = {"result": "PASS", "context": {"commit": commit}, "libraries": {abi: {"sha256": hashlib.sha256(abi.encode()).hexdigest()} for abi in ("arm64-v8a", "armeabi-v7a")},
                    "apk": {"sha256": hashlib.sha256(apk.read_bytes()).hexdigest()}}
        (directory / "apk-provenance.json").write_text(json.dumps(manifest))
        return directory

    def compare(self, a, b):
        out = self.root / "comparison.json"
        process = subprocess.run([sys.executable, str(SCRIPT), str(a), str(b), str(out)], capture_output=True)
        return process.returncode, json.loads(out.read_text())

    def test_equal(self):
        code, result = self.compare(self.build("a"), self.build("b"))
        self.assertEqual((code, result["result"]), (0, "IDENTICAL"))

    def test_difference(self):
        code, result = self.compare(self.build("a"), self.build("b", b"different"))
        self.assertEqual((code, result["result"]), (1, "DIFFERENT"))
        self.assertEqual(result["changed_zip_entries"], ["classes.dex"])

    def test_commit_mismatch(self):
        code, result = self.compare(self.build("a"), self.build("b", commit="b"))
        self.assertEqual((code, result["result"]), (2, "ERROR"))

    def test_signature_rejected(self):
        code, result = self.compare(self.build("a"), self.build("b", signature=True))
        self.assertEqual((code, result["result"]), (2, "ERROR"))


if __name__ == "__main__":
    unittest.main()
