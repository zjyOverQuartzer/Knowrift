"""Inventory for this Windows build. License names are upstream declarations, not clearance."""

import csv
import json
from pathlib import Path
import re
import xml.etree.ElementTree as xml


def maven_license(pom, repository):
    """A number of Maven artifacts only declare their license on the parent POM."""
    visited = set()
    while pom.is_file() and pom not in visited:
        visited.add(pom)
        project = xml.parse(pom)
        names = [name.text.strip() for name in project.findall("./{*}licenses/{*}license/{*}name") if name.text]
        if names:
            return " | ".join(names)
        parent = project.find("./{*}parent")
        if parent is None:
            break
        group, name, version = [parent.findtext("{*}" + field) for field in ("groupId", "artifactId", "version")]
        if not (group and name and version):
            break
        pom = repository / group.replace(".", "/") / name / version / f"{name}-{version}.pom"
    return "REVIEW"


def java_libraries(listing):
    for line in listing.splitlines():
        if ":jar:" not in line:
            continue
        match = re.fullmatch(r"\s*([^:]+):([^:]+):jar:([^:]+):([^:]+):(.+?\.jar)(?: -- .*)?\s*", line)
        if not match:
            raise ValueError("Unrecognized Maven dependency listing")
        group, name, version, scope, file = match.groups()
        pom = Path(file).with_suffix(".pom")
        repository = pom.parents[2 + len(group.split("."))]
        link = "https://repo.maven.apache.org/maven2/" + pom.relative_to(repository).as_posix()
        yield ("Maven", f"{group}:{name}", version, scope, maven_license(pom, repository), link)


def write_inventory(output, desktop, maven_list, cargo_metadata):
    rows = list(java_libraries(maven_list))
    if not rows:
        raise ValueError("Maven returned no dependencies")
    installed = json.loads((desktop / "node_modules/.package-lock.json").read_text(encoding="utf-8"))
    for path, package in installed["packages"].items():
        name = path.rsplit("node_modules/", 1)[1]
        scope = "dev" if package.get("dev") else "frontend"
        rows.append(("npm", name, package["version"], scope, package.get("license") or "REVIEW",
                     package["resolved"]))
    for package in json.loads(cargo_metadata)["packages"]:
        if package["source"] is None:
            continue
        name, version = package["name"], package["version"]
        rows.append(("Cargo", name, version, "windows-msvc", package["license"] or "REVIEW",
                     f"https://crates.io/crates/{name}/{version}"))
    with output.open("x", encoding="utf-8-sig", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(("ecosystem", "component", "version", "scope", "declared_license", "source"))
        writer.writerows(sorted(rows))
    print(f"Inventory: {len(rows)} rows, {sum(r[4] == 'REVIEW' for r in rows)} missing declarations")
