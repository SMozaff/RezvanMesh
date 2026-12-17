import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("osv", Path(__file__).resolve().parents[1] / "phase00_osv_audit.py")
osv = importlib.util.module_from_spec(spec)
spec.loader.exec_module(osv)
PACKAGE = {"group": "example", "artifact": "demo", "version": "1.0", "scopes": ["debug"]}


class TestAudit(unittest.TestCase):
    def test_complete_zero(self):
        rows, raw = osv.audit([PACKAGE], lambda q: {"results": [{} for _ in q]})
        self.assertEqual(len(rows), 2)
        self.assertFalse(any(row["vulns"] for row in rows))
        self.assertEqual(len(raw), 1)

    def test_positive_and_pagination(self):
        def query(q):
            return {"results": [
                {"vulns": [{"id": "TEST-2"}]} if "page_token" in item else
                {"vulns": [{"id": "TEST-1"}], "next_page_token": "more"}
                for item in q
            ]}
        rows, raw = osv.audit([PACKAGE], query)
        self.assertEqual(len(raw), 2)
        self.assertEqual([x["id"] for x in rows[0]["vulns"]], ["TEST-1", "TEST-2"])

    def test_partial_is_error(self):
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            osv.audit([PACKAGE], lambda q: {"results": [{}]})

    def test_loop_is_error(self):
        with self.assertRaisesRegex(ValueError, "Repeated"):
            osv.audit([PACKAGE], lambda q: {"results": [{"next_page_token": "loop"} for _ in q]})

    def test_empty_is_error(self):
        with self.assertRaisesRegex(ValueError, "Empty"):
            osv.audit([], lambda q: {})


if __name__ == "__main__":
    unittest.main()
