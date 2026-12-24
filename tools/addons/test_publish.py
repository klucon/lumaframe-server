# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka

import base64
import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

PUBLISH = Path(__file__).with_name("publish.py")


class PublishTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.key = self.dir / "key.pem"
        subprocess.run(["openssl", "genpkey", "-algorithm", "ed25519", "-out", str(self.key)], check=True, capture_output=True)
        self.catalog = self.dir / "catalog"
        self.catalog.mkdir()
        previous = {"id": "demo", "version": "0.1.0", "apiVersion": 1, "runtime": {"mainClass": "Demo"}, "settings": []}
        package = {"descriptor": base64.b64encode(json.dumps(previous).encode()).decode()}
        (self.catalog / "catalog.json").write_text(json.dumps({"extensions": [{"id": "demo", "version": "0.1.0", "package": package}]}))

    def package(self, version, extra=None):
        path = self.dir / f"lumaframe-addon-demo-{version}.zip"
        manifest = {"id": "demo", "name": "Demo", "version": version, "points": ["video-on-demand"], **(extra or {})}
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr(f"lumaframe-addon-demo-{version}/manifest.json", json.dumps(manifest))
        return path

    def publish(self, package, *extra):
        return subprocess.run(
            [sys.executable, str(PUBLISH), str(package), "--catalog", str(self.catalog), "--key", str(self.key), "--key-id", "test",
             "--base-url", "https://repo.example/v1", "--cs", "Změna", "--en", "Change", *extra],
            capture_output=True, text=True,
        )

    def test_new_version_is_signed_and_carries_runtime(self):
        result = self.publish(self.package("0.2.0", {"points": ["video-on-demand", "live-tv"], "publicStreams": True}))
        self.assertEqual(0, result.returncode, result.stderr)
        entry = json.loads((self.catalog / "catalog.json").read_text())["extensions"][0]
        descriptor = json.loads(base64.b64decode(entry["package"]["descriptor"]))
        self.assertEqual("0.2.0", entry["version"])
        self.assertEqual({"mainClass": "Demo"}, descriptor["runtime"], "runtime from the previous version")
        self.assertEqual(2, descriptor["apiVersion"], "live TV = protocol 2")
        self.assertTrue(descriptor["publicStreams"])
        self.assertTrue(entry["publicStreams"])
        self.assertEqual("https://repo.example/v1/extensions/demo/0.2.0/lumaframe-addon-demo-0.2.0.zip", descriptor["url"])
        self.assertEqual(["Změna"], entry["changelog"][0]["changes"]["cs"])
        (self.dir / "d.bin").write_bytes(base64.b64decode(entry["package"]["descriptor"]))
        (self.dir / "s.bin").write_bytes(base64.b64decode(entry["package"]["signature"]))
        verify = subprocess.run(
            ["openssl", "pkeyutl", "-verify", "-inkey", str(self.key), "-rawin", "-in", str(self.dir / "d.bin"), "-sigfile", str(self.dir / "s.bin")],
            capture_output=True, text=True,
        )
        self.assertIn("Signature Verified Successfully", verify.stdout)

    def test_runtime_overrides_previous_settings(self):
        # a settings change of type url → urls is applied from the --runtime file in later releases too
        runtime = self.dir / "runtime.json"
        settings = [{"key": "playlist", "env": "DEMO_PLAYLIST", "type": "urls", "required": True}]
        runtime.write_text(json.dumps({"apiVersion": 1, "runtime": {"mainClass": "Demo"}, "settings": settings}))
        result = self.publish(self.package("0.2.0"), "--runtime", str(runtime))
        self.assertEqual(0, result.returncode, result.stderr)
        entry = json.loads((self.catalog / "catalog.json").read_text())["extensions"][0]
        self.assertEqual(settings, json.loads(base64.b64decode(entry["package"]["descriptor"]))["settings"])

    def test_same_or_older_version_is_refused(self):
        self.assertNotEqual(0, self.publish(self.package("0.1.0")).returncode)
        self.assertEqual("0.1.0", json.loads((self.catalog / "catalog.json").read_text())["extensions"][0]["version"])


if __name__ == "__main__":
    unittest.main()
