"""Audit selected Maven versions against OSV; no clean result on partial/API failure."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import sys
import urllib.request

URL = "https://api.osv.dev/v1/querybatch"
# Gradle's graph does not reliably identify the backing Maven repository.
# Query both canonical Maven Central and Google Maven ecosystem names.
ECOSYSTEMS = ("Maven", "Maven:https://maven.google.com")


def post(queries):
    data = json.dumps({"queries": queries}).encode()
    request = urllib.request.Request(URL, data=data, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


def audit(packages, query=post):
    if not packages:
        raise ValueError("Empty inventory")
    items = []
    for package in packages:
        name = f"{package['group']}:{package['artifact']}"
        version = package["version"]
        if not version or not package["group"] or not package["artifact"]:
            raise ValueError("Invalid Maven coordinates")
        for ecosystem in ECOSYSTEMS:
            items.append({"package": {"name": name, "ecosystem": ecosystem}, "version": version})
    if len({json.dumps(x, sort_keys=True) for x in items}) != len(items):
        raise ValueError("Duplicate inventory coordinates")
    records = [{"query": item, "vulns": []} for item in items]
    pending = list(enumerate(items))
    seen = set()
    raw = []
    while pending:
        batch, pending = pending[:100], pending[100:]
        queries = [item for _, item in batch]
        response = query(queries)
        results = response["results"]
        if not isinstance(results, list) or len(results) != len(batch):
            raise ValueError("Incomplete OSV response")
        raw.append({"queries": queries, "response": response})
        for (index, item), result in zip(batch, results):
            if not isinstance(result, dict) or set(result) - {"vulns", "next_page_token"}:
                raise ValueError("Unexpected OSV result fields")
            vulns = result.get("vulns", [])
            if not isinstance(vulns, list) or any(not v.get("id") for v in vulns):
                raise ValueError("Invalid vulnerability response")
            records[index]["vulns"].extend(vulns)
            token = result.get("next_page_token")
            if token:
                if (index, token) in seen:
                    raise ValueError("Repeated OSV page token")
                seen.add((index, token))
                pending.append((index, {**item, "page_token": token}))
    return records, raw


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inventory", type=Path)
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    report = {"schema": 1, "endpoint": URL, "timestamp_utc": datetime.now(timezone.utc).isoformat()}
    try:
        data = args.inventory.read_bytes()
        inventory = json.loads(data)
        if inventory["schema"] != 1:
            raise ValueError("Unknown inventory schema")
        report["inventory_sha256"] = hashlib.sha256(data).hexdigest()
        records, raw = audit(inventory["packages"])
        findings = [r for r in records if r["vulns"]]
        report.update({"packages": len(inventory["packages"]), "queries": len(records),
                       "findings": findings, "raw": raw,
                       "result": "FINDINGS" if findings else "NO_KNOWN_MATCHES"})
        code = 1 if findings else 0
    except Exception as exc:
        report.update({"result": "ERROR", "error": str(exc)})
        code = 2
    args.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    print("Android OSV:", report["result"], "packages:", report.get("packages", 0))
    return code


if __name__ == "__main__":
    sys.exit(main())
