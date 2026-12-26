import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import android_notices


POM_TEMPLATE = """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  {parent}
  <groupId>{group}</groupId>
  <artifactId>{artifact}</artifactId>
  <version>{version}</version>
  <packaging>{packaging}</packaging>
  {licenses}
</project>
"""


class AndroidNoticesTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.cache = Path(self.temp.name) / "cache"

    def tearDown(self):
        self.temp.cleanup()

    def write_pom(
        self,
        coordinate,
        *,
        licenses="",
        packaging="jar",
        parent="",
    ):
        group, artifact, version = coordinate.split(":")
        directory = self.cache / group / artifact / version / "hash"
        directory.mkdir(parents=True)
        path = directory / f"{artifact}-{version}.pom"
        path.write_text(
            POM_TEMPLATE.format(
                group=group,
                artifact=artifact,
                version=version,
                packaging=packaging,
                licenses=licenses,
                parent=parent,
            ),
            encoding="utf-8",
        )
        return path

    def write_artifact(self, coordinate, entries=None):
        group, artifact, version = coordinate.split(":")
        directory = self.cache / group / artifact / version / "artifact"
        directory.mkdir(parents=True)
        path = directory / f"{artifact}-{version}.jar"
        with zipfile.ZipFile(path, "w") as archive:
            for name, text in (entries or {}).items():
                archive.writestr(name, text)
        return path

    def test_parse_resolves_versions_and_ignores_projects_constraints_and_duplicates(self):
        tree = """
+--- project :core:ble
+--- io.ktor:ktor-server-core:2.3.12
|    \\--- io.ktor:ktor-server-core-jvm:2.3.12
+--- org.jetbrains.kotlin:kotlin-stdlib:2.0.0 -> 2.0.21 (*)
+--- org.jetbrains.kotlin:kotlin-stdlib-common:2.0.21 (c)
\\--- org.slf4j:slf4j-api:1.7.36
"""
        self.assertEqual(
            android_notices.parse_dependency_tree(tree),
            [
                "io.ktor:ktor-server-core-jvm:2.3.12",
                "io.ktor:ktor-server-core:2.3.12",
                "org.jetbrains.kotlin:kotlin-stdlib:2.0.21",
                "org.slf4j:slf4j-api:1.7.36",
            ],
        )

    def test_collect_reads_parent_license_and_embedded_notices(self):
        apache = """
<licenses><license>
  <name>The Apache Software License, Version 2.0</name>
  <url>https://www.apache.org/licenses/LICENSE-2.0.txt</url>
</license></licenses>
"""
        mit = """
<licenses><license>
  <name>MIT License</name>
  <url>https://opensource.org/licenses/MIT</url>
</license></licenses>
"""
        self.write_pom("example:apache:1.0", licenses=apache)
        self.write_artifact(
            "example:apache:1.0",
            {"META-INF/NOTICE.txt": "Example Apache notice\n"},
        )
        parent = """
<parent><groupId>example</groupId><artifactId>parent</artifactId>
<version>1.0</version></parent>
"""
        self.write_pom("example:parent:1.0", licenses=mit, packaging="pom")
        self.write_pom("example:child:2.0", parent=parent)
        self.write_artifact(
            "example:child:2.0",
            {"META-INF/LICENSE.md": "Example child license\n"},
        )

        records = android_notices.collect_dependencies(
            "example:apache:1.0\nexample:child:2.0",
            self.cache,
        )

        self.assertEqual(records[0].licenses, ("Apache-2.0",))
        self.assertEqual(records[1].licenses, ("MIT",))
        self.assertEqual(
            records[0].embedded_texts[0].text,
            "Example Apache notice\n",
        )
        self.assertEqual(
            records[1].embedded_texts[0].name,
            "META-INF/LICENSE.md",
        )

    def test_collect_skips_pom_only_bill_of_materials(self):
        self.write_pom("example:platform-bom:1.0", packaging="pom")
        records = android_notices.collect_dependencies(
            "example:platform-bom:1.0",
            self.cache,
        )
        self.assertEqual(records, [])

    def test_gradle_metadata_module_without_binary_retains_its_license(self):
        self.write_pom(
            "example:metadata:1.0",
            licenses="""
<licenses><license><name>Apache-2.0</name></license></licenses>
""",
        )
        module = (
            self.cache
            / "example"
            / "metadata"
            / "1.0"
            / "module"
            / "metadata-1.0.module"
        )
        module.parent.mkdir(parents=True)
        module.write_text("{}", encoding="utf-8")
        records = android_notices.collect_dependencies(
            "example:metadata:1.0",
            self.cache,
        )
        self.assertEqual(records[0].licenses, ("Apache-2.0",))
        self.assertEqual(records[0].embedded_texts, ())

    def test_missing_binary_without_gradle_metadata_fails_closed(self):
        self.write_pom(
            "example:missing-binary:1.0",
            licenses="""
<licenses><license><name>Apache-2.0</name></license></licenses>
""",
        )
        with self.assertRaisesRegex(
            android_notices.NoticeError,
            "missing JAR/AAR.*example:missing-binary:1.0",
        ):
            android_notices.collect_dependencies(
                "example:missing-binary:1.0",
                self.cache,
            )

    def test_pom_gradle_metadata_marker_allows_missing_redirected_binary(self):
        pom = self.write_pom(
            "example:redirected:1.0",
            licenses="""
<licenses><license><name>Apache-2.0</name></license></licenses>
""",
        )
        pom.write_text(
            pom.read_text(encoding="utf-8").replace(
                "<modelVersion>",
                "<!-- do_not_remove: published-with-gradle-metadata -->\n<modelVersion>",
            ),
            encoding="utf-8",
        )
        records = android_notices.collect_dependencies(
            "example:redirected:1.0",
            self.cache,
        )
        self.assertEqual(records[0].licenses, ("Apache-2.0",))
        self.assertEqual(records[0].embedded_texts, ())

    def test_supplemental_pom_cache_is_used_for_missing_primary_metadata(self):
        supplemental = Path(self.temp.name) / "supplemental"
        coordinate = "example:external:1.0"
        group, artifact, version = coordinate.split(":")
        directory = supplemental / group / artifact / version / "download"
        directory.mkdir(parents=True)
        (directory / f"{artifact}-{version}.pom").write_text(
            POM_TEMPLATE.format(
                group=group,
                artifact=artifact,
                version=version,
                packaging="jar",
                licenses="""
<licenses><license><name>Apache-2.0</name></license></licenses>
""",
                parent="",
            ),
            encoding="utf-8",
        )
        self.write_artifact(coordinate)
        records = android_notices.collect_dependencies(
            coordinate,
            self.cache,
            supplemental_poms=supplemental,
        )
        self.assertEqual(records[0].licenses, ("Apache-2.0",))

    def test_unknown_license_fails_closed(self):
        self.write_pom(
            "example:unknown:1.0",
            licenses="""
<licenses><license><name>Custom license</name></license></licenses>
""",
        )
        self.write_artifact("example:unknown:1.0")
        with self.assertRaisesRegex(
            android_notices.NoticeError,
            "unrecognized license.*example:unknown:1.0",
        ):
            android_notices.collect_dependencies(
                "example:unknown:1.0",
                self.cache,
            )

    def test_missing_pom_fails_closed(self):
        with self.assertRaisesRegex(
            android_notices.NoticeError,
            "missing POM.*example:missing:1.0",
        ):
            android_notices.collect_dependencies(
                "example:missing:1.0",
                self.cache,
            )

    def test_render_contains_inventory_notices_and_full_license_texts(self):
        record = android_notices.DependencyNotice(
            coordinate="example:library:1.0",
            licenses=("Apache-2.0",),
            embedded_texts=(
                android_notices.EmbeddedText(
                    name="META-INF/NOTICE",
                    text="Copyright Example\n",
                ),
            ),
        )
        rendered = android_notices.render_notices(
            [record],
            {"Apache-2.0": "FULL APACHE TEXT\n"},
            reference_notice="REFERENCE MIT NOTICE\n",
        )
        self.assertIn("example:library:1.0", rendered)
        self.assertIn("Copyright Example", rendered)
        self.assertIn("FULL APACHE TEXT", rendered)
        self.assertIn("REFERENCE MIT NOTICE", rendered)


if __name__ == "__main__":
    unittest.main()
