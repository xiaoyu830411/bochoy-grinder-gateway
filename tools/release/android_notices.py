#!/usr/bin/env python3
"""Generate fail-closed third-party notices from a Gradle dependency tree."""

import argparse
import re
import sys
import zipfile
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from io import BytesIO
from pathlib import Path


COORDINATE = re.compile(
    r"(?P<group>[A-Za-z0-9_.-]+):(?P<artifact>[A-Za-z0-9_.-]+):"
    r"(?P<requested>[^\s]+)(?:\s+->\s+(?P<resolved>[^\s]+))?"
)
LICENSE_NAMES = {
    "apache-2.0": "Apache-2.0",
    "apache 2": "Apache-2.0",
    "apache 2.0": "Apache-2.0",
    "apache license 2.0": "Apache-2.0",
    "apache license, version 2.0": "Apache-2.0",
    "the apache license, version 2.0": "Apache-2.0",
    "the apache software license, version 2.0": "Apache-2.0",
    "apache software license, version 2.0": "Apache-2.0",
    "mit": "MIT",
    "mit license": "MIT",
    "the mit license": "MIT",
}
MAVEN = {"m": "http://maven.apache.org/POM/4.0.0"}


class NoticeError(Exception):
    pass


@dataclass(frozen=True)
class EmbeddedText:
    name: str
    text: str


@dataclass(frozen=True)
class DependencyNotice:
    coordinate: str
    licenses: tuple
    embedded_texts: tuple


def parse_dependency_tree(text):
    """Return sorted unique resolved Maven coordinates, excluding constraints."""
    coordinates = set()
    for line in text.splitlines():
        if line.rstrip().endswith("(c)"):
            continue
        match = COORDINATE.search(line)
        if match is None:
            continue
        version = match.group("resolved") or match.group("requested")
        coordinates.add(
            f"{match.group('group')}:{match.group('artifact')}:{version}"
        )
    return sorted(coordinates)


def _pom_path(cache_root, coordinate, supplemental_poms=None):
    group, artifact, version = coordinate.split(":", 2)
    roots = [cache_root]
    if supplemental_poms is not None:
        roots.append(Path(supplemental_poms))
    for root in roots:
        base = root / group / artifact / version
        paths = sorted(base.glob(f"*/{artifact}-{version}.pom"))
        if paths:
            return paths[0]
    raise NoticeError(f"missing POM for {coordinate} under {base}")


def _read_pom(cache_root, coordinate, supplemental_poms=None):
    path = _pom_path(cache_root, coordinate, supplemental_poms)
    try:
        return ET.parse(path).getroot()
    except ET.ParseError as error:
        raise NoticeError(f"invalid POM for {coordinate}: {error}") from error


def _child_text(root, path):
    child = root.find(path, MAVEN)
    return child.text.strip() if child is not None and child.text else None


def _license_names(cache_root, coordinate, visited=None, supplemental_poms=None):
    visited = set() if visited is None else visited
    if coordinate in visited:
        raise NoticeError(f"parent POM cycle at {coordinate}")
    visited.add(coordinate)
    root = _read_pom(cache_root, coordinate, supplemental_poms)
    licenses = root.find("m:licenses", MAVEN)
    names = []
    if licenses is not None:
        for license_node in licenses.findall("m:license", MAVEN):
            name = _child_text(license_node, "m:name")
            if name:
                names.append(name)
    if names:
        return names
    parent = root.find("m:parent", MAVEN)
    if parent is None:
        raise NoticeError(f"missing license declaration for {coordinate}")
    parent_coordinate = ":".join(
        (
            _child_text(parent, "m:groupId"),
            _child_text(parent, "m:artifactId"),
            _child_text(parent, "m:version"),
        )
    )
    return _license_names(cache_root, parent_coordinate, visited, supplemental_poms)


def _normalized_license(name, coordinate):
    normalized = " ".join(name.strip().lower().split())
    try:
        return LICENSE_NAMES[normalized]
    except KeyError as error:
        raise NoticeError(
            f"unrecognized license {name!r} for {coordinate}; review it explicitly"
        ) from error


def _artifact_path(cache_root, coordinate, metadata_only=False):
    group, artifact, version = coordinate.split(":", 2)
    base = cache_root / group / artifact / version
    paths = sorted(base.glob(f"*/{artifact}-{version}.[ja][aa][rr]"))
    if not paths:
        if metadata_only or list(base.glob(f"*/{artifact}-{version}.module")):
            return None
        raise NoticeError(f"missing JAR/AAR for {coordinate} under {base}")
    return paths[0]


def _zip_embedded_texts(archive, prefix=""):
    texts = []
    for info in archive.infolist():
        if info.is_dir():
            continue
        name = f"{prefix}{info.filename}"
        upper = info.filename.upper()
        if "LICENSE" in upper or "NOTICE" in upper:
            if info.file_size > 1024 * 1024:
                raise NoticeError(f"embedded license/notice is too large: {name}")
            text = archive.read(info).decode("utf-8-sig")
            texts.append(EmbeddedText(name=name, text=text))
        elif info.filename == "classes.jar" and prefix == "":
            with zipfile.ZipFile(BytesIO(archive.read(info))) as nested:
                texts.extend(_zip_embedded_texts(nested, prefix="classes.jar!/"))
    return tuple(texts)


def _embedded_texts(path):
    try:
        with zipfile.ZipFile(path) as archive:
            return _zip_embedded_texts(archive)
    except (zipfile.BadZipFile, UnicodeError) as error:
        raise NoticeError(f"cannot read embedded notices in {path}: {error}") from error


def collect_dependencies(tree, cache_root, supplemental_poms=None):
    cache_root = Path(cache_root)
    records = []
    for coordinate in parse_dependency_tree(tree):
        root = _read_pom(cache_root, coordinate, supplemental_poms)
        packaging = _child_text(root, "m:packaging") or "jar"
        if packaging == "pom":
            continue
        licenses = tuple(
            sorted(
                {
                    _normalized_license(name, coordinate)
                    for name in _license_names(
                        cache_root,
                        coordinate,
                        supplemental_poms=supplemental_poms,
                    )
                }
            )
        )
        pom_path = _pom_path(cache_root, coordinate, supplemental_poms)
        metadata_only = (
            "do_not_remove: published-with-gradle-metadata"
            in pom_path.read_text(encoding="utf-8")
        )
        artifact_path = _artifact_path(cache_root, coordinate, metadata_only)
        records.append(
            DependencyNotice(
                coordinate=coordinate,
                licenses=licenses,
                embedded_texts=(
                    _embedded_texts(artifact_path)
                    if artifact_path is not None
                    else ()
                ),
            )
        )
    return records


def _indented(text):
    return "\n".join(f"    {line}" for line in text.rstrip("\n").splitlines())


def render_notices(records, license_texts, reference_notice):
    required = {license_id for record in records for license_id in record.licenses}
    missing = sorted(required - set(license_texts))
    if missing:
        raise NoticeError(f"missing full license texts for: {', '.join(missing)}")
    lines = [
        "# Third-Party Notices",
        "",
        "This notice accompanies the Android Gateway beta. Package versions come",
        "from the resolved releaseRuntimeClasspath dependency tree. License names",
        "are read from Maven POMs, including parent POM inheritance. Embedded",
        "LICENSE and NOTICE entries are retained below. This file also preserves",
        "the MIT notice of the reference Bochoy Grinder Android project.",
        "",
        "## Resolved package inventory",
        "",
    ]
    for record in records:
        lines.append(f"- `{record.coordinate}` — {', '.join(record.licenses)}")
    lines.extend(("", "## Embedded LICENSE and NOTICE texts", ""))
    embedded_count = 0
    for record in records:
        for embedded in record.embedded_texts:
            embedded_count += 1
            lines.extend(
                (
                    f"### {record.coordinate} — {embedded.name}",
                    "",
                    _indented(embedded.text),
                    "",
                )
            )
    if embedded_count == 0:
        lines.extend(("No embedded LICENSE or NOTICE entries were found.", ""))
    for license_id in sorted(required):
        lines.extend(
            (
                f"## {license_id} full license text",
                "",
                _indented(license_texts[license_id]),
                "",
            )
        )
    lines.extend(("## Reference Bochoy Grinder Android MIT notice", ""))
    lines.extend((_indented(reference_notice), ""))
    return "\n".join(lines)


def _license_files(values):
    result = {}
    for value in values or []:
        license_id, separator, filename = value.partition("=")
        if not separator or not license_id or not filename:
            raise NoticeError("--license must use SPDX-ID=path")
        result[license_id] = Path(filename).read_text(encoding="utf-8")
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dependencies", required=True, type=Path)
    parser.add_argument("--gradle-cache", required=True, type=Path)
    parser.add_argument("--supplemental-poms", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--license", action="append", required=True)
    parser.add_argument("--reference-notice", required=True, type=Path)
    args = parser.parse_args(argv)
    try:
        records = collect_dependencies(
            args.dependencies.read_text(encoding="utf-8"),
            args.gradle_cache,
            supplemental_poms=args.supplemental_poms,
        )
        rendered = render_notices(
            records,
            _license_files(args.license),
            args.reference_notice.read_text(encoding="utf-8"),
        )
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(rendered, encoding="utf-8")
    except (NoticeError, OSError) as error:
        parser.exit(1, f"error: {error}\n")
    print(f"Wrote {args.output} with {len(records)} runtime dependencies")


if __name__ == "__main__":
    main()
