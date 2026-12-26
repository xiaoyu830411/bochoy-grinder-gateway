import re
import unittest
from pathlib import Path

import yaml


PROJECT_ROOT = Path(__file__).resolve().parents[2]
RELEASE_NAME = "bochoy-grinder-gateway-stable-1.0.0"
REPOSITORY = "https://github.com/xiaoyu830411/bochoy-grinder-gateway"


def read(relative):
    return (PROJECT_ROOT / relative).read_text(encoding="utf-8")


class ReleaseMetadataTest(unittest.TestCase):
    def test_rust_package_and_lockfile_identify_the_stable_release(self):
        manifest = read("rust/Cargo.toml")
        package = re.search(r"(?ms)^\[package\]\n(.*?)(?=^\[|\Z)", manifest)
        self.assertIsNotNone(package)
        fields = package.group(1)
        self.assertRegex(fields, r'(?m)^version = "1\.0\.0"$')
        self.assertRegex(fields, r'(?m)^license = "MIT"$')
        self.assertRegex(fields, rf'(?m)^repository = "{re.escape(REPOSITORY)}"$')
        self.assertRegex(
            read("rust/Cargo.lock"),
            r'\[\[package\]\]\nname = "bochoy-gateway"\nversion = "1\.0\.0"',
        )

    def test_android_metadata_retains_build_sequence_and_uses_stable_version(self):
        build_file = read("android/app/build.gradle.kts")
        self.assertRegex(build_file, r'(?m)^\s*versionName = "1\.0\.0"$')
        self.assertRegex(build_file, r'(?m)^\s*versionCode = 2$')

    def test_android_release_signing_material_is_locally_ignored(self):
        self.assertIn(".signing/", read("android/.gitignore").splitlines())

    def test_signed_android_apk_asset_and_limits_are_documented(self):
        asset = "bochoy-grinder-gateway-1.0.0-android.apk"
        for relative in ("README.md", "README.zh-CN.md"):
            with self.subTest(readme=relative):
                self.assertIn(asset, read(relative))

        release_notes = read(f"docs/releases/{RELEASE_NAME}.md")
        self.assertIn(asset, release_notes)
        self.assertNotIn("No Android APK is included", release_notes)
        self.assertNotIn("本次不包含 Android APK", release_notes)
        self.assertRegex(
            release_notes,
            r"Certificate SHA-256: `(?:[0-9A-F]{2}:){31}[0-9A-F]{2}`",
        )

        verification = read("docs/VERIFICATION.md")
        self.assertIn(asset, verification)
        self.assertIn("signed APK was not installed", verification)

    def test_reference_project_mit_notice_is_not_reassigned(self):
        notices = (
            "tools/release/license_texts/Bochoy-Grinder-Android-MIT.txt",
            "android/THIRD_PARTY_NOTICES.md",
        )
        for relative in notices:
            with self.subTest(relative=relative):
                self.assertIn("Copyright (c) 2026 Bochoy Grinder\n", read(relative))

    def test_native_workflow_gates_artifacts_on_tests_builds_and_smoke_checks(self):
        workflow_path = PROJECT_ROOT / ".github/workflows/build-release.yml"
        self.assertTrue(workflow_path.is_file(), "Native release workflow is missing")
        document = yaml.safe_load(workflow_path.read_text(encoding="utf-8"))
        triggers = document.get("on", document.get(True))
        self.assertIn("workflow_dispatch", triggers)
        self.assertEqual(document.get("permissions"), {"contents": "read"})

        expected = {
            "windows": (
                "windows-latest",
                "x86_64-pc-windows-msvc",
                "bochoy-gateway-1.0.0-x86_64-pc-windows-msvc.zip",
            ),
            "linux": (
                "ubuntu-latest",
                "x86_64-unknown-linux-gnu",
                "bochoy-gateway-1.0.0-x86_64-unknown-linux-gnu.tar.gz",
            ),
        }
        jobs = document.get("jobs", {})
        self.assertEqual(set(jobs), set(expected))
        for job_name, (runner, target, archive) in expected.items():
            with self.subTest(job=job_name):
                job = jobs[job_name]
                self.assertEqual(job.get("runs-on"), runner)
                steps = job.get("steps", [])
                run_steps = [step.get("run", "") for step in steps]
                commands = "\n".join(run_steps)
                self.assertIn("cargo test --locked", commands)
                self.assertIn(
                    f"cargo build --locked --release --target {target}", commands
                )
                self.assertIn("--version", commands)
                self.assertIn("--help", commands)
                self.assertIn("actions/setup-python@v5", str(steps))
                self.assertIn("actions/setup-node@v4", str(steps))
                test_index = next(
                    index
                    for index, command in enumerate(run_steps)
                    if "cargo test --locked" in command
                )
                build_index = next(
                    index
                    for index, command in enumerate(run_steps)
                    if f"cargo build --locked --release --target {target}" in command
                )
                upload_index = next(
                    index
                    for index, step in enumerate(steps)
                    if step.get("uses", "").startswith("actions/upload-artifact@")
                )
                self.assertLess(test_index, build_index)
                self.assertLess(build_index, upload_index)
                upload = steps[upload_index]
                self.assertTrue(
                    upload.get("uses", "").startswith("actions/upload-artifact@v4")
                )
                self.assertEqual(upload.get("with", {}).get("name"), job_name)
                self.assertIn(archive, upload.get("with", {}).get("path", ""))

        linux_commands = "\n".join(
            step.get("run", "") for step in jobs["linux"]["steps"]
        )
        self.assertIn("libdbus-1-dev", linux_commands)
        self.assertIn("pkg-config", linux_commands)

    def test_rust_tests_select_a_python_launcher_for_each_host(self):
        helper = PROJECT_ROOT / "rust/tests/support/mod.rs"
        self.assertTrue(helper.is_file(), "Shared Rust test Python launcher is missing")
        source = helper.read_text(encoding="utf-8")
        self.assertIn('#[cfg(windows)]', source)
        self.assertIn('"python"', source)
        self.assertIn('#[cfg(not(windows))]', source)
        self.assertIn('"python3"', source)
        for relative in (
            "rust/tests/diagnostics.rs",
            "rust/tests/diagnostics_http.rs",
        ):
            with self.subTest(relative=relative):
                test_source = read(relative)
                self.assertIn("mod support;", test_source)
                self.assertIn("support::python_command()", test_source)
                self.assertNotIn('Command::new("python3")', test_source)


class ReleaseDocumentationTest(unittest.TestCase):
    def test_bilingual_documents_and_ai_prompts_are_present_and_linked(self):
        required = (
            "README.md",
            "README.zh-CN.md",
            "AGENTS.md",
            "docs/AI_DEVELOPMENT_PROMPT.md",
            "docs/AI_DEVELOPMENT_PROMPT.zh-CN.md",
            f"docs/releases/{RELEASE_NAME}.md",
        )
        missing = [relative for relative in required if not (PROJECT_ROOT / relative).is_file()]
        self.assertEqual(missing, [])

        english = read("README.md")
        chinese = read("README.zh-CN.md")
        self.assertIn("(README.zh-CN.md)", english)
        self.assertIn("(README.md)", chinese)
        for document in (english, chinese):
            self.assertIn(RELEASE_NAME, document)
            self.assertIn("(docs/AI_DEVELOPMENT_PROMPT.md)", document)
            self.assertIn("(docs/AI_DEVELOPMENT_PROMPT.zh-CN.md)", document)

        for relative in required[3:5]:
            with self.subTest(relative=relative):
                prompt = read(relative)
                self.assertIn("Red-Green-Refactor", prompt)
                self.assertIn("CLAUDE.md", prompt)
                self.assertIn("[Describe the feature or fix]", prompt)

        release_notes = read(f"docs/releases/{RELEASE_NAME}.md")
        self.assertIn("## English", release_notes)
        self.assertIn("## 简体中文", release_notes)
        self.assertIn(RELEASE_NAME, release_notes)


if __name__ == "__main__":
    unittest.main()
