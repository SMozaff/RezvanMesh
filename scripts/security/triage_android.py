"""Collect exact advisory ranges and verification review for an independently hashed candidate."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

BASE = "https://api.osv.dev/v1/vulns/"
CENTRAL = "https://repo.maven.apache.org/maven2/"
PINNED = {
    "osv-report.json": "ea91b794b13786b856def7a687f8cc3b223076791a22a312c17148a966b63a1b",
    "resolved-dependencies.json": "7524e3a008912013e17a041c9421be9437bd832854ab39195c2ac4582adb42f9",
    "checksum-candidate.xml": "455ac6e8a0a68adecaa731a79a59ea141c3392d8ed5bce8000306d7afaf01563",
    "signature-candidate.xml": "d88ed36f858a2e60c4e9a02ad5508da47033bcf87d6e8968e5ec606f808199dc",
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read_inputs(directory):
    data = {}
    for name, expected in PINNED.items():
        content = (directory / name).read_bytes()
        if sha(content) != expected:
            raise ValueError(f"{name}: pinned evidence digest mismatch")
        data[name] = content
    return data


def fetch_advisory(advisory_id):
    if not re.fullmatch(r"[A-Za-z0-9._-]+", advisory_id):
        raise ValueError("Invalid advisory ID")
    with urllib.request.urlopen(BASE + urllib.parse.quote(advisory_id, safe=""), timeout=30) as response:
        value = json.load(response)
    if value.get("id") != advisory_id:
        raise ValueError("Advisory response ID mismatch")
    return value


def triage(inventory, scan, fetch=fetch_advisory):
    packages = {(f"{p['group']}:{p['artifact']}", p["version"]): p["scopes"] for p in inventory["packages"]}
    if scan["result"] != "FINDINGS":
        raise ValueError("Expected known finding baseline")
    matches = scan["findings"]
    ids = sorted({v["id"] for f in matches for v in f["vulns"]})
    def collect(advisory_id):
        try:
            return advisory_id, fetch(advisory_id), None
        except Exception as exc:
            return advisory_id, None, str(exc)
    with ThreadPoolExecutor(max_workers=6) as pool:
        results = list(pool.map(collect, ids))
    raw = {id_: detail for id_, detail, err in results if detail is not None}
    errors = {id_: err for id_, detail, err in results if err is not None}
    rows = []
    for finding in matches:
        q = finding["query"]
        package = q["package"]
        name, version = package["name"], q["version"]
        scopes = packages[(name, version)]
        for vulnerability in finding["vulns"]:
            id_ = vulnerability["id"]
            detail = raw.get(id_, {})
            affected = [a for a in detail.get("affected", [])
                        if a.get("package", {}).get("name") == name
                        and a.get("package", {}).get("ecosystem") == package["ecosystem"]]
            ranges = [r for a in affected for r in a.get("ranges", [])]
            fixed = sorted({e["fixed"] for r in ranges if r["type"] != "GIT"
                            for e in r.get("events", []) if "fixed" in e})
            rows.append({"package": name, "version": version, "scopes": scopes,
                         "advisory": id_, "aliases": detail.get("aliases", []),
                         "severity": detail.get("severity", []),
                         "withdrawn": detail.get("withdrawn"),
                         "matching_ranges": ranges, "fixed_version_events": fixed,
                         "affected_record_found": bool(affected),
                         "review": "REQUIRED"})
    incomplete = any(not row["affected_record_found"] for row in rows)
    return {"rows": rows, "raw_advisories": raw, "fetch_errors": errors,
            "result": "INCOMPLETE" if errors or incomplete else "COLLECTED_NOT_REMEDIATED"}


def tag(node):
    return node.tag.rsplit("}", 1)[-1]


def checksum_map(root):
    records = {}
    for component in root.iter():
        if tag(component) != "component":
            continue
        gav = tuple(component.attrib[n] for n in ("group", "name", "version"))
        for artifact in component:
            if tag(artifact) != "artifact":
                continue
            hashes = sorted({entry.attrib["value"].lower() for entry in artifact if tag(entry) == "sha256"})
            if any(not re.fullmatch(r"[a-f0-9]{64}", value) for value in hashes):
                raise ValueError("Invalid SHA-256 metadata")
            key = (*gav, artifact.attrib["name"])
            if key in records:
                raise ValueError("Duplicate artifact metadata")
            records[key] = hashes
    return records


def published_checksum(key, allowed):
    group, artifact, version, filename = key
    segments = group.split(".") + [artifact, version, filename]
    if any(not re.fullmatch(r"[A-Za-z0-9_.+-]+", x) or x in (".", "..") for x in segments):
        raise ValueError("Unsafe Maven path")
    url = CENTRAL + "/".join(urllib.parse.quote(x, safe="") for x in segments) + ".sha256"
    try:
        with urllib.request.urlopen(url, timeout=20) as r:
            data = r.read(4096).decode("ascii").strip()
        match = re.fullmatch(r"([0-9a-fA-F]{64})(?:\s+\S+)?", data)
        if not match:
            return {"status": "UNAVAILABLE", "url": url, "reason": "Not a SHA-256 file"}
        observed = match.group(1).lower()
        return {"status": "MATCH" if observed in allowed else "MISMATCH",
                "url": url, "published_sha256": observed}
    except (OSError, ValueError, UnicodeError) as exc:
        return {"status": "UNAVAILABLE", "url": url, "reason": str(exc)}


def verification_review(checksum_xml, signature_xml, focus, lookup=published_checksum):
    checksum, signature = ET.fromstring(checksum_xml), ET.fromstring(signature_xml)
    a, b = checksum_map(checksum), checksum_map(signature)
    ignored = [n.attrib for n in signature.iter() if tag(n) == "ignored-key"]
    trusts = [n.attrib for n in signature.iter() if tag(n) == "trusted-key"]
    chosen = [(key, hashes) for key, hashes in a.items()
              if (f"{key[0]}:{key[1]}", key[2]) in focus]
    def check(record):
        key, hashes = record
        if not hashes:
            return {"artifact": key, "expected_sha256": hashes, "status": "UNAVAILABLE"}
        return {"artifact": key, "expected_sha256": hashes, **lookup(key, hashes)}
    with ThreadPoolExecutor(max_workers=6) as pool:
        published = list(pool.map(check, chosen))
    return {"checksum_artifact_count": len(a), "signature_artifact_count": len(b),
            "checksum_sets_equal": a == b, "ignored_keys": ignored,
            "trusted_key_scopes": trusts, "published_checksums": published,
            "result": "REVIEW_REQUIRED"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    data = read_inputs(args.candidate)
    inv = json.loads(data["resolved-dependencies.json"])
    scan = json.loads(data["osv-report.json"])
    if scan["inventory_sha256"] != sha(data["resolved-dependencies.json"]):
        raise ValueError("Audit inventory identity mismatch")
    report = triage(inv, scan)
    report["timestamp_utc"] = datetime.now(timezone.utc).isoformat()
    (args.output / "advisory-triage.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    focus = {(row["package"], row["version"]) for row in report["rows"]}
    verification = verification_review(data["checksum-candidate.xml"], data["signature-candidate.xml"], focus)
    (args.output / "verification-review.json").write_text(json.dumps(verification, indent=2, sort_keys=True) + "\n")
    print("Advisory collection:", report["result"], "pairs:", len(report["rows"]))
    print("Checksum review:", verification["result"], "ignored keys:", len(verification["ignored_keys"]))
    return 1 if report["result"] == "INCOMPLETE" or not verification["checksum_sets_equal"] or any(
        item["status"] == "MISMATCH" for item in verification["published_checksums"]) else 0


if __name__ == "__main__":
    sys.exit(main())
