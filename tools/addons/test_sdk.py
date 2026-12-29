# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka

import json
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import sdk  # noqa: E402

MANIFEST = {
    "id": "radio", "name": "Internet radio", "version": "0.1.0", "author": "Ondřej Klučka", "license": "AGPL-3.0-or-later",
    "homepage": "https://github.com/klucon/lumaframe-addons",
    "description": {"cs": "Rádia", "en": "Radio"}, "points": ["live-tv"], "domains": ["de1.api.radio-browser.info"],
    "publicStreams": True,
    "pages": [{"id": "stations", "label": {"cs": "Stanice", "en": "Stations"}, "widgets": ["live-categories", "live-stream"]}],
    "settings": [
        {"key": "countries", "env": "RADIO_COUNTRIES", "type": "text", "page": "stations", "label": {"cs": "Země", "en": "Countries"}},
        {"key": "limit", "env": "RADIO_LIMIT", "type": "choice", "default": "100", "page": "stations", "label": {"en": "Limit"},
         "options": [{"value": "100", "label": {"en": "100"}}]},
    ],
}
RUNTIME = {"apiVersion": 2, "runtime": {"mainClass": "cz.klucon.lumaframe.addon.radio.MainKt", "tokenEnv": "RADIO_ADDON_TOKEN",
                                        "portEnv": "RADIO_PORT", "bindEnv": "RADIO_BIND", "envPrefix": "RADIO"}}


def changed(**fields):
    return {**json.loads(json.dumps(MANIFEST)), **fields}


class ValidateTest(unittest.TestCase):
    def test_valid(self):
        self.assertEqual([], sdk.validate(MANIFEST, RUNTIME))

    def test_problems_are_all_reported(self):
        problems = sdk.validate(changed(id="Radio!", version="1", domains=["Example.COM"], points=["metadata"]))
        self.assertEqual(6, len(problems), problems)

    def test_settings(self):
        bad = changed(settings=[{"key": "x", "env": "lower", "type": "choice", "default": "9", "page": "nowhere", "label": {"en": "X"},
                                 "options": [{"value": "1", "label": {"en": "1"}}]}])
        problems = " | ".join(sdk.validate(bad))
        self.assertIn("env must match", problems)
        self.assertIn("default '9' is not one of the options", problems)
        self.assertIn("page 'nowhere' is not declared", problems)

    def test_widgets_follow_points(self):
        problems = sdk.validate(changed(pages=[{"id": "stations", "label": {"en": "S"}, "widgets": ["vod-categories"]}]))
        self.assertTrue(any("widget 'vod-categories'" in p for p in problems), problems)

    def test_runtime(self):
        runtime = json.loads(json.dumps(RUNTIME))
        runtime["runtime"]["envPrefix"] = "OTHER"
        self.assertTrue(any("start with OTHER_" in p for p in sdk.validate(MANIFEST, runtime)))
        self.assertTrue(any("apiVersion 1" in p for p in sdk.validate(MANIFEST, {**RUNTIME, "apiVersion": 1})))


class SkeletonTest(unittest.TestCase):
    def test_new_addon_is_valid(self):
        for point in sorted(sdk.POINTS):
            files = sdk.skeleton("my-tv", "My TV", point)
            manifest = json.loads(files["src/main/resources/manifest.json"])
            manifest["author"] = "Somebody"
            self.assertEqual([], sdk.validate(manifest, json.loads(files["runtime.json"])), point)
            self.assertIn("cz/klucon/lumaframe/addon/mytv/Main.kt", " ".join(files))

    def test_command_refuses_existing_folder(self):
        target = Path(tempfile.mkdtemp())
        (target / "file").write_text("x")
        self.assertEqual(2, sdk.main(["new", "demo", "--name", "Demo", "--point", "live-tv", "--dir", str(target)]))
        empty = target / "new"
        self.assertEqual(0, sdk.main(["new", "demo", "--name", "Demo", "--point", "live-tv", "--dir", str(empty)]))
        self.assertTrue((empty / "runtime.json").is_file())
        self.assertTrue((empty / "gradle/wrapper/gradle-wrapper.properties").is_file())


class DocsTest(unittest.TestCase):
    def test_docs(self):
        text = sdk.docs(MANIFEST)
        self.assertIn("| `RADIO_LIMIT` | choice | 100 | Limit |", text)
        self.assertIn("`de1.api.radio-browser.info`", text)
        self.assertIn("publicStreams", text)


class ProbeTest(unittest.TestCase):
    def test_probe_live_addon(self):
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def answer(self, status, body):
                data = json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                self.answer(200, {"status": "ok"})

            def do_POST(self):
                if self.headers.get("Authorization") != "Bearer secret":
                    return self.answer(401, {"error": "token"})
                self.rfile.read(int(self.headers.get("Content-Length", 0)))
                bodies = {"/v1/test": {"status": "ok"}, "/v1/categories": [{"id": "c", "name": "C"}],
                          "/v1/channels": {"total": 3, "items": []}}
                self.answer(200, bodies[self.path])

        server = HTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            url = f"http://127.0.0.1:{server.server_address[1]}"
            results = sdk.probe(url, "secret", "live-tv")
            self.assertEqual(["/health", "/v1/manifest", "/v1/test", "/v1/categories", "/v1/channels"], [r[0] for r in results])
            self.assertTrue(all(r[1] == 200 for r in results))
            self.assertEqual("3 channels", results[-1][3])
            self.assertEqual(401, sdk.probe(url, "wrong", "live-tv")[2][1])
        finally:
            server.shutdown()


if __name__ == "__main__":
    unittest.main()
