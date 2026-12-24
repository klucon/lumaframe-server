# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka

import json
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

import runner


class AddonLifetimeTest(unittest.TestCase):
    def test_process_outlives_http_request_thread(self):
        parents = []

        class Process:
            @staticmethod
            def poll():
                return None

        class Addon:
            def __init__(self, config, package, jre, files=None, host=None, data=None):
                self.config = config
                self.worker = Process()
                self.creator = threading.current_thread()
                parents.append(self.creator)

            def call(self, method, route, body):
                return self.creator.is_alive()

            def close(self):
                pass

        with tempfile.TemporaryDirectory() as directory, patch.object(runner, "Running", Addon):
            root = Path(directory)
            (root / "packages" / "fixture" / ("0" * 64)).mkdir(parents=True)
            config = {"id": "fixture", "hash": "0" * 64, "mainClass": "test.addon.Main",
                      "domains": [], "tokenEnv": "TEST_TOKEN", "portEnv": "TEST_PORT",
                      "bindEnv": "TEST_BIND", "settings": {}}
            launcher = runner.Launcher(root, root)
            socket = root / "runner.sock"
            with runner.UnixServer(str(socket), runner.api_handler(launcher)) as server:
                runner.serve_in_thread(server)
                try:
                    for action in ("search", "detail", "episodes", "playback"):
                        connection = runner.UnixConnection(socket)
                        try:
                            request = json.dumps(config | {"action": action, "body": {}})
                            connection.request("POST", "/v1/invoke", request)
                            self.assertEqual(json.loads(connection.getresponse().read()), {"result": True})
                        finally:
                            connection.close()
                    self.assertEqual(len(parents), 1)
                    self.assertTrue(parents[0].is_alive())
                finally:
                    server.shutdown()
                    launcher.close()
                self.assertFalse(parents[0].is_alive())


class PublicSocketTest(unittest.TestCase):
    def test_ipv4_is_tried_before_ipv6(self):
        infos = [
            (runner.socket.AF_INET6, runner.socket.SOCK_STREAM, 6, "", ("2606:4700:4409::ac40:970c", 443, 0, 0)),
            (runner.socket.AF_INET, runner.socket.SOCK_STREAM, 6, "", ("104.18.36.244", 443)),
        ]
        tried = []

        class Fake:
            def __init__(self, family, kind, protocol):
                self.family = family

            def settimeout(self, value):
                pass

            def connect(self, address):
                tried.append(address[0])

            def close(self):
                pass

        with patch.object(runner.socket, "getaddrinfo", return_value=infos), patch.object(runner.socket, "socket", Fake):
            runner.public_socket("ws.cms.jyxo.cz")
        self.assertEqual(["104.18.36.244"], tried)


class EgressTest(unittest.TestCase):
    domains = {"api.example.org"}
    endpoints = runner.endpoint_set(["iptv.example.net:8080", "10.0.0.1:80"])

    def target(self, line):
        return runner.egress_target(line.split(), self.domains, self.endpoints)

    def test_https_to_declared_domain_only_on_443(self):
        self.assertEqual(self.target("CONNECT api.example.org:443 HTTP/1.1"), ("api.example.org", 443, None))
        self.assertIsNone(self.target("CONNECT api.example.org:8443 HTTP/1.1"))
        self.assertIsNone(self.target("CONNECT evil.example.com:443 HTTP/1.1"))

    def test_endpoint_from_settings_allows_port_and_plain_http(self):
        self.assertEqual(self.target("CONNECT iptv.example.net:8080 HTTP/1.1"), ("iptv.example.net", 8080, None))
        self.assertEqual(
            self.target("GET http://iptv.example.net:8080/player_api.php?a=1 HTTP/1.1"),
            ("iptv.example.net", 8080, "GET /player_api.php?a=1 HTTP/1.1"),
        )
        self.assertEqual(self.target("GET http://10.0.0.1/ HTTP/1.1"), ("10.0.0.1", 80, "GET / HTTP/1.1"))

    def test_plain_http_elsewhere_is_refused(self):
        self.assertIsNone(self.target("GET http://iptv.example.net/ HTTP/1.1"), "another port")
        self.assertIsNone(self.target("GET http://api.example.org/ HTTP/1.1"), "a declared domain only over HTTPS")
        self.assertIsNone(self.target("GET /relative HTTP/1.1"))

    def test_runtime_config_validates_endpoints(self):
        base = {"id": "fixture", "hash": "0" * 64, "mainClass": "test.addon.Main", "domains": [],
                "tokenEnv": "TEST_TOKEN", "portEnv": "TEST_PORT", "bindEnv": "TEST_BIND", "settings": {}}
        self.assertEqual(runner.runtime_config(base)["endpoints"], [])
        self.assertEqual(runner.runtime_config(base | {"endpoints": ["iptv.example.net:8080"]})["endpoints"],
                         ["iptv.example.net:8080"])
        for bad in (["iptv.example.net"], ["iptv.example.net:0"], ["a:1"] * 5, ["host name:80"]):
            with self.assertRaises(ValueError):
                runner.runtime_config(base | {"endpoints": bad})


    def test_wildcard_domain_allows_subdomains_only(self):
        domains = {"*.googlevideo.com", "youtube.com"}
        self.assertTrue(runner.domain_allowed("rr3---sn-2gb7sn7k.googlevideo.com", domains))
        self.assertFalse(runner.domain_allowed("googlevideo.com", domains), "a wildcard domain does not include the domain itself")
        self.assertFalse(runner.domain_allowed("evilgooglevideo.com", domains))
        self.assertFalse(runner.domain_allowed("www.youtube.com", domains), "without a wildcard only an exact match")
        self.assertEqual(runner.egress_target("CONNECT a.googlevideo.com:443 HTTP/1.1".split(), domains, frozenset())[0],
                         "a.googlevideo.com")

    def test_download_config_defaults_and_limits(self):
        base = {"id": "fixture", "hash": "0" * 64, "mainClass": "test.addon.Main", "domains": ["*.googlevideo.com"],
                "tokenEnv": "TEST_TOKEN", "portEnv": "TEST_PORT", "bindEnv": "TEST_BIND", "settings": {}}
        config = runner.runtime_config(base)
        self.assertEqual((config["tools"], config["folders"], config["resources"], config["longConnections"]),
                         ([], [], [384, 1], False))
        full = runner.runtime_config(base | {"tools": ["ffmpeg", "node"], "folders": ["/media/yt", "/media/yt"],
                                             "resources": {"memory": 1024, "cpus": 2}, "longConnections": True})
        self.assertEqual((full["folders"], full["resources"], full["longConnections"]), (["/media/yt"], [1024, 2], True))
        for bad in ({"tools": ["bash"]}, {"tools": ["node", "node"]}, {"resources": {"memory": 64}},
                    {"resources": {"cpus": "2"}}, {"folders": ["/x"] * 33}):
            with self.assertRaises(ValueError):
                runner.runtime_config(base | bad)


class HostTest(unittest.TestCase):
    def test_folder_maps_server_path_to_host_and_refuses_escape(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            (root / "yt" / "kanal").mkdir(parents=True)
            (root / "jine").mkdir()
            (root / "yt" / "odkaz").symlink_to(root / "jine")
            host = runner.Host(folders=[("/media/library", str(root / "yt"))])
            self.assertEqual(host.folder("/media/library/kanal"), ("/media/library/kanal", root / "yt" / "kanal"))
            self.assertEqual(host.folder("/media/library"), ("/media/library", root / "yt"))
            for bad in ("/media/library/../jine", "/media/library/odkaz", "/media/library2", "/media/library/chybi", "relativni"):
                with self.assertRaises(ValueError, msg=bad):
                    host.folder(bad)

    def test_sandbox_gets_tools_folders_and_capped_resources(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            (root / "yt").mkdir()
            tool = root / "ffmpeg"
            tool.write_text("")
            tool.chmod(0o755)
            host = runner.Host({"ffmpeg": tool}, [("/media/library", str(root / "yt"))], max_memory=1024, max_cpus=2)
            config = {"tools": ["ffmpeg"], "folders": ["/media/library"], "resources": [4096, 4], "longConnections": True}
            command = runner.sandbox_command("unit", root / "pkg", root / "jre", root / "ipc", None, runner.mounts(config, host))
            self.assertIn("MemoryMax=1024M", command)
            self.assertIn("CPUQuota=200%", command)
            self.assertIn("TasksMax=256", command)
            at = command.index(str(tool))
            self.assertEqual(command[at - 1:at + 2], ["--ro-bind", str(tool), "/tools/ffmpeg"])
            self.assertIn("/etc/alternatives", command)
            at = command.index(str(root / "yt"))
            self.assertEqual(command[at - 1:at + 2], ["--bind", str(root / "yt"), "/media/library"])
            with self.assertRaises(ValueError):
                runner.mounts(config | {"tools": ["node"]}, host)
            plain = runner.sandbox_command("unit", root / "pkg", root / "jre", root / "ipc")
            self.assertIn("MemoryMax=384M", plain)
            self.assertNotIn("/etc/alternatives", plain)
            self.assertNotIn("--bind", [a for a in plain if a == "--bind" and plain[plain.index(a) + 2] != "/ipc"])


class AddonFilesTest(unittest.TestCase):
    def test_files_directory_is_bound_read_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.assertIsNone(runner.addon_files(root, "m3u"))
            (root / "files" / "m3u").mkdir(parents=True)
            files = runner.addon_files(root, "m3u")
            self.assertEqual(root / "files" / "m3u", files)
            command = runner.sandbox_command("unit", root / "pkg", root / "jre", root / "ipc", files)
            at = command.index(str(files))
            self.assertEqual(["--ro-bind", str(files), "/files"], command[at - 1:at + 2])
            self.assertNotIn("/files", runner.sandbox_command("unit", root / "pkg", root / "jre", root / "ipc"))

    def test_data_directory_is_created_and_bound(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.assertIsNone(runner.addon_data(root, "ytdlp"), "nothing without an installed package")
            (root / "packages" / "ytdlp").mkdir(parents=True)
            data = runner.addon_data(root, "ytdlp")
            self.assertEqual(root / "packages" / "ytdlp" / "data", data)
            self.assertTrue(data.is_dir())
            command = runner.sandbox_command("unit", root / "pkg", root / "jre", root / "ipc", None, {"data": data})
            index = command.index(runner.DATA_DIR)
            self.assertEqual(["--bind", str(data)], command[index - 2:index])
            self.assertNotIn(runner.DATA_DIR, runner.sandbox_command("unit", root / "pkg", root / "jre", root / "ipc"))

    def test_symlinked_data_directory_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "packages" / "ytdlp").mkdir(parents=True)
            (root / "elsewhere").mkdir()
            (root / "packages" / "ytdlp" / "data").symlink_to(root / "elsewhere")
            self.assertIsNone(runner.addon_data(root, "ytdlp"))

    def test_symlinked_files_directory_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "elsewhere").mkdir()
            (root / "files").mkdir()
            (root / "files" / "m3u").symlink_to(root / "elsewhere")
            self.assertIsNone(runner.addon_files(root, "m3u"))

if __name__ == "__main__":
    unittest.main()


class ErrorDetailTest(unittest.TestCase):
    def test_text_chyby_od_doplnku(self):
        self.assertEqual(runner.error_detail({"error": "Oneplay returned HTTP 500 (user.profile.select)"}), "Oneplay returned HTTP 500 (user.profile.select)")
        self.assertEqual(runner.error_detail({"error": "a\nb\x00c"}), "a b c")
        self.assertEqual(len(runner.error_detail({"error": "x" * 1000})), runner.MAX_DETAIL)
        self.assertIsNone(runner.error_detail({"error": 5}))
        self.assertIsNone(runner.error_detail(["error"]))
        self.assertIsNone(runner.error_detail({"error": "  "}))

