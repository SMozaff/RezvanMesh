import unittest
from triage_android import triage, verification_review

INV = {"packages": [{"group": "g", "artifact": "a", "version": "1", "scopes": ["buildscript"]}]}
SCAN = {"result": "FINDINGS", "findings": [{"query": {"package": {"name": "g:a", "ecosystem": "Maven"},
         "version": "1"}, "vulns": [{"id": "TEST-1"}]}]}
DETAIL = {"id": "TEST-1", "affected": [{"package": {"name": "g:a", "ecosystem": "Maven"},
          "ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "0"}, {"fixed": "2"}]}]}]}
XML = b'<verification-metadata><components><component group="g" name="a" version="1"><artifact name="a-1.jar"><sha256 value="' + b'a'*64 + b'"/></artifact></component></components></verification-metadata>'


class TriageTests(unittest.TestCase):
    def test_exact_package_fixed_event(self):
        r = triage(INV, SCAN, lambda _: DETAIL)
        self.assertEqual(r["result"], "COLLECTED_NOT_REMEDIATED")
        self.assertEqual(r["rows"][0]["fixed_version_events"], ["2"])

    def test_missing_details_fail(self):
        def missing(_):
            raise OSError("network")
        self.assertEqual(triage(INV, SCAN, missing)["result"], "INCOMPLETE")

    def test_no_matching_package_fail(self):
        self.assertEqual(triage(INV, SCAN, lambda _: {"id": "TEST-1"})["result"], "INCOMPLETE")

    def test_verified_checksum_not_trust_approval(self):
        r = verification_review(XML, XML, {("g:a", "1")}, lambda key, hashes: {"status": "MATCH"})
        self.assertEqual(r["result"], "REVIEW_REQUIRED")
        self.assertTrue(r["checksum_sets_equal"])
        self.assertEqual(r["published_checksums"][0]["status"], "MATCH")

    def test_changed_checksum_detected(self):
        r = verification_review(XML, XML.replace(b'a'*64, b'b'*64),
                                {("g:a", "1")}, lambda key, hashes: {"status": "MISMATCH"})
        self.assertFalse(r["checksum_sets_equal"])


if __name__ == "__main__":
    unittest.main()
