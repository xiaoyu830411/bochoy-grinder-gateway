import subprocess
import unittest
from pathlib import Path


PROJECT_ROOT = Path(__file__).resolve().parents[2]
EXPECTED_COPYRIGHT = "Copyright (c) 2026 bochoy-grinder-gateway"


class GatewayIndependenceTest(unittest.TestCase):
    def test_first_party_licenses_identify_the_gateway_project(self):
        for relative in ("LICENSE", "contract/LICENSE", "android/LICENSE"):
            with self.subTest(license=relative):
                lines = (PROJECT_ROOT / relative).read_text(encoding="utf-8").splitlines()
                copyright_lines = [line for line in lines if line.startswith("Copyright (c)")]
                self.assertEqual(copyright_lines, [EXPECTED_COPYRIGHT])

    def test_contract_owns_a_generic_loopback_http_client(self):
        script = PROJECT_ROOT / "contract" / "conformance" / "live_client.js"
        self.assertTrue(script.is_file(), "Gateway must own its generic HTTP conformance client")
        result = subprocess.run(
            ["node", "--check", str(script)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_default_rust_and_android_tests_have_no_external_client_source_references(self):
        sources = list((PROJECT_ROOT / "rust" / "tests").rglob("*.rs"))
        sources += [
            path
            for path in (PROJECT_ROOT / "android").rglob("*.kt")
            if "test" in path.parts or "androidTest" in path.parts
        ]
        external_package = "plu" + "gin"
        old_script = "live" + "_gateway.js"
        forbidden = (
            f"../../{external_package}/",
            f"{external_package}/test/{old_script}",
            old_script,
            f"Live{external_package.capitalize()}FakeGatewayTest",
            f"real_{external_package}_script",
            f"real live {external_package}",
        )
        violations = []
        for source in sources:
            text = source.read_text(encoding="utf-8")
            for marker in forbidden:
                if marker in text:
                    violations.append(f"{source.relative_to(PROJECT_ROOT)}: {marker}")
        self.assertEqual(violations, [])

    def test_external_fake_service_requires_an_explicit_ignored_rust_test(self):
        source = (PROJECT_ROOT / "rust" / "tests" / "generic_client_loopback.rs").read_text(
            encoding="utf-8"
        )
        self.assertIn(
            '#[ignore = "explicit external fake HTTP service"]\n'
            '#[tokio::test]\n'
            'async fn external_fake_http_service()',
            source,
        )


if __name__ == "__main__":
    unittest.main()
