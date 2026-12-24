#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
"""Lumaframe host add-on runner. Listens only on a private Unix socket."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import fcntl
import http.client
import ipaddress
import json
import os
import re
import secrets
import select
import signal
import shutil
import socket
import socketserver
import stat
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler
from pathlib import Path

# Configuration: up to 12 settings of 20,000 characters each (a list of addresses, as on the server)
MAX_INPUT = 512 * 1024
MAX_OUTPUT = 2 * 1024 * 1024
PORT, PROXY = 8096, 8097
DATA_DIR, DATA_ENV = "/data", "LUMAFRAME_ADDON_DATA"
CALL_TIMEOUT = 18
ID = re.compile(r"[a-z0-9][a-z0-9-]{1,40}")
HASH = re.compile(r"[a-f0-9]{64}")
ENV = re.compile(r"[A-Z][A-Z0-9_]{2,60}")
MAIN = re.compile(r"[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)+")
DOMAIN = re.compile(r"(\*\.)?[a-z0-9-]+(\.[a-z0-9-]+)+")
ACTIONS = {"test", "browse", "search", "detail", "episodes", "playback", "vod-categories", "categories", "channels", "stream", "guide-source", "guide",
           "download-start", "download-status", "download-stop"}
# Downloads: tools from the server, writing to library folders and limits according to the signed manifest.
TOOL = re.compile(r"ffmpeg|ffprobe|node")
DEFAULT_MEMORY, DEFAULT_CPUS, DEFAULT_TASKS = 384, 1, 64
DOWNLOAD_TASKS = 256
# A long connection (video download) is closed only after this long without data transfer, not after CALL_TIMEOUT.
IDLE_TIMEOUT = 120
MAX_FOLDERS = 32
# Server address from the add-on settings (protocol 2), confirmed by the administrator: host:port, plain HTTP allowed.
ENDPOINT = re.compile(r"([a-z0-9-]+(?:\.[a-z0-9-]+)+|[0-9]{1,3}(?:\.[0-9]{1,3}){3}):([0-9]{1,5})")
MAX_ENDPOINTS = 16
MAX_SETTING = 20_000
# Variables through which settings could change the behaviour of the runtime instead of the add-on.
RESERVED_ENV = frozenset({"PATH", "HOME", "CLASSPATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "PYTHONPATH"})
PROVIDER_ERRORS = {
    "result-expired", "stream-unavailable", "stream-limit", "not-found", "provider-auth", "provider-error", "catalog-unsupported",
    "provider-playback", "provider-profile", "provider-account", "provider-system",
}


class ProviderError(Exception):
    """Provider error: a code for the server and optionally a text from the add-on (for the add-on log)."""

    def __init__(self, code, detail=None):
        super().__init__(code)
        self.detail = detail


MAX_DETAIL = 300


def error_detail(decoded):
    """Error text from the add-on for the log: a string only, without control characters, truncated."""
    text = decoded.get("error") if isinstance(decoded, dict) else None
    if not isinstance(text, str):
        return None
    text = "".join(ch if ch.isprintable() else " " for ch in text).strip()
    return text[:MAX_DETAIL] or None


def relay(first, second, idle=None):
    """Relay data in both directions without storing the content. Without `idle` the fixed CALL_TIMEOUT limit applies; with it
    the connection lasts while data flows and ends after `idle` seconds without transfer (downloads)."""
    for conn in (first, second):
        conn.settimeout(idle or CALL_TIMEOUT)
    sockets = {first: second, second: first}
    deadline = time.monotonic() + (idle or CALL_TIMEOUT)
    while (remaining := deadline - time.monotonic()) > 0:
        readable, _, _ = select.select(list(sockets), [], [], remaining)
        for source in readable:
            data = source.recv(65536)
            if not data:
                return
            sockets[source].sendall(data)
        if idle and readable:
            deadline = time.monotonic() + idle


def domain_allowed(host, domains):
    """Domain from the manifest: an exact match, or `*.example.com` = any subdomain (not the domain itself)."""
    return host in domains or any(item.startswith("*.") and host.endswith(item[1:]) for item in domains)


class ThreadServer(socketserver.ThreadingMixIn):
    daemon_threads = True
    block_on_close = False

    def handle_error(self, request, client_address):
        # Network and application inputs may only end up in their own session.
        pass


class UnixServer(ThreadServer, socketserver.UnixStreamServer):
    pass


class TcpServer(ThreadServer, socketserver.TCPServer):
    allow_reuse_address = True


def public_socket(host, port=443):
    # IPv4 first: if the server has a public IPv6 address without a working IPv6 route, an IPv6 connection only times out
    # and the add-on gives up in the meantime (Oneplay "provider-error"). IPv6 is tried only after IPv4.
    addresses = sorted(socket.getaddrinfo(host, port, type=socket.SOCK_STREAM), key=lambda info: info[0] != socket.AF_INET)
    for family, kind, protocol, _, address in addresses:
        if not ipaddress.ip_address(address[0]).is_global:
            continue
        conn = socket.socket(family, kind, protocol)
        conn.settimeout(5)
        try:
            conn.connect(address)
            return conn
        except OSError:
            conn.close()
    raise OSError("The target is not reachable at a public address")


def egress_target(request, domains, endpoints):
    """Target of an outgoing connection: CONNECT to a declared domain (443) or to the confirmed server address,
    plain HTTP (absolute URL in the request) only to the confirmed server address."""
    if len(request) != 3:
        return None
    method, target, _ = request
    if method == "CONNECT":
        match = re.fullmatch(r"([a-z0-9.-]+):([0-9]{1,5})", target)
        if match and (match[2] == "443" and domain_allowed(match[1], domains) or (match[1], int(match[2])) in endpoints):
            return match[1], int(match[2]), None
        return None
    match = re.fullmatch(r"http://([a-z0-9.-]+)(?::([0-9]{1,5}))?(/[^\s]*)?", target)
    if not match:
        return None
    host, port, path = match[1], int(match[2] or 80), match[3] or "/"
    return (host, port, f"{method} {path} HTTP/1.1") if (host, port) in endpoints else None


def connect_handler(domains, endpoints=frozenset(), idle=None):
    limit = threading.BoundedSemaphore(8)

    class Connect(socketserver.StreamRequestHandler):
        def handle(self):
            if not limit.acquire(blocking=False):
                return
            try:
                self.request.settimeout(5)
                request = self.rfile.readline(4097).decode("ascii").rstrip("\r\n").split()
                target = egress_target(request, domains, endpoints)
                if target is None:
                    self.wfile.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
                    return
                headers, header_bytes = [], 0
                while True:
                    header = self.rfile.readline(2049)
                    header_bytes += len(header)
                    if header_bytes > 8192 or not header:
                        return
                    if header == b"\r\n":
                        break
                    # Proxy and keep-alive headers do not belong to the target; one connection = one request.
                    name = header.split(b":", 1)[0].strip().lower()
                    if name not in (b"proxy-connection", b"proxy-authorization", b"connection", b"keep-alive"):
                        headers.append(header)
                host, port, line = target
                with public_socket(host, port) as upstream:
                    if line is None:
                        self.wfile.write(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                    else:
                        upstream.sendall(line.encode("ascii") + b"\r\n" + b"".join(headers) + b"Connection: close\r\n\r\n")
                    relay(self.request, upstream, idle)
            except (OSError, ValueError, UnicodeDecodeError):
                pass
            finally:
                limit.release()

    # Do not read past the header separator. The following bytes belong to the tunnel.
    Connect.rbufsize = 0
    return Connect


def tunnel_handler(connect, idle=None):
    class Tunnel(socketserver.BaseRequestHandler):
        def handle(self):
            with connect() as other:
                relay(self.request, other, idle)
    return Tunnel


def connect_unix(path):
    conn = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    conn.settimeout(CALL_TIMEOUT)
    try:
        # The add-on process may change its own IPC directory. Connecting through the open
        # socket inode prevents redirecting the endpoint with a symlink.
        fd = os.open(path, os.O_PATH | os.O_NOFOLLOW)
        try:
            if not stat.S_ISSOCK(os.fstat(fd).st_mode):
                raise OSError("Invalid Unix socket")
            conn.connect(f"/proc/self/fd/{fd}")
        finally:
            os.close(fd)
        return conn
    except OSError:
        conn.close()
        raise


def serve_in_thread(server):
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


def inside():
    """This branch runs inside the sandbox. It connects local HTTP with the dedicated sockets."""
    config = json.loads(sys.stdin.buffer.readline(MAX_INPUT))
    run = Path("/ipc")
    inbound = tunnel_handler(lambda: socket.create_connection(("127.0.0.1", PORT), timeout=3))
    outbound = tunnel_handler(lambda: connect_unix(run / "egress.sock"), IDLE_TIMEOUT if config.get("longConnections") else None)
    with UnixServer(str(run / "addon.sock"), inbound) as listener, TcpServer(("127.0.0.1", PROXY), outbound) as proxy:
        serve_in_thread(listener)
        serve_in_thread(proxy)
        return inside_java(config, run)


def inside_java(config, run):
    env = dict(config["settings"])
    env[config["tokenEnv"]] = config["token"]
    env[config["portEnv"]] = str(PORT)
    env[config["bindEnv"]] = "127.0.0.1"
    env["LANG"] = "C.UTF-8"
    if Path(DATA_DIR).is_dir():
        env[DATA_ENV] = DATA_DIR
    proxy = [f"-D{scheme}.proxy{option}={value}" for scheme in ("http", "https")
             for option, value in (("Host", "127.0.0.1"), ("Port", PROXY))]
    return subprocess.call(
        ["/jre/bin/java", "-Xmx128m", "-XX:ActiveProcessorCount=2", *proxy, "-cp", "/addon/*", config["mainClass"]],
        env=env, stdin=subprocess.DEVNULL, cwd=run,
    )


class UnixConnection(http.client.HTTPConnection):
    def __init__(self, path):
        super().__init__("localhost", timeout=CALL_TIMEOUT)
        self.path = path

    def connect(self):
        self.sock = connect_unix(self.path)


class Running:
    def __init__(self, config, package, jre, files=None, host=None, data=None):
        self.config = config
        self.token = secrets.token_urlsafe(32)
        self.directory = tempfile.TemporaryDirectory(prefix="lf-addon-", dir=f"/run/user/{os.getuid()}")
        self.path = Path(self.directory.name)
        self.unit = "lumaframe-addon-" + secrets.token_hex(10)
        idle = IDLE_TIMEOUT if config["longConnections"] else None
        self.egress = UnixServer(str(self.path / "egress.sock"), connect_handler(set(config["domains"]), endpoint_set(config["endpoints"]), idle))
        self.worker = None
        try:
            serve_in_thread(self.egress)
            self.worker = subprocess.Popen(
                sandbox_command(self.unit, package, jre, self.path, files, mounts(config, host) | {"data": data}),
                stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            self.worker.stdin.write(json.dumps(config | {"token": self.token}).encode() + b"\n")
            self.worker.stdin.close()
            self.wait_for_health()
        except BaseException:
            self.close()
            raise

    def wait_for_health(self):
        deadline = time.monotonic() + 7
        while time.monotonic() < deadline and self.worker.poll() is None:
            try:
                self.call("GET", "/health")
                return
            except (OSError, ValueError, http.client.HTTPException):
                time.sleep(.15)
        raise OSError("The add-on did not start in the sandbox")

    def call(self, method, route, body=None):
        conn = UnixConnection(self.path / "addon.sock")
        try:
            headers = {"Authorization": "Bearer " + self.token, "Content-Type": "application/json"}
            conn.request(method, route, None if body is None else json.dumps(body).encode(), headers)
            response = conn.getresponse()
            data = response.read(MAX_OUTPUT + 1)
            if len(data) > MAX_OUTPUT:
                raise ValueError("The response is too large")
            if response.status == 404 and route == "/v1/browse":
                raise ProviderError("catalog-unsupported")
            decoded = json.loads(data)
            if response.status != 200:
                code = decoded.get("errorCode") if isinstance(decoded, dict) else None
                raise ProviderError(
                    code if isinstance(code, str) and code in PROVIDER_ERRORS else "provider-error",
                    error_detail(decoded),
                )
            return decoded
        finally:
            conn.close()

    def close(self):
        # The proxy and the temporary folder are cleaned up even when the process cannot be stopped in time.
        try:
            if self.worker is not None and self.worker.poll() is None:
                try:
                    subprocess.run(
                        ["systemctl", "--user", "kill", "--signal=KILL", self.unit + ".scope"],
                        timeout=4, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False,
                    )
                except (OSError, subprocess.TimeoutExpired):
                    pass
                self.worker.kill()
                self.worker.wait(timeout=4)
        finally:
            try:
                self.egress.shutdown()
                self.egress.server_close()
            finally:
                self.directory.cleanup()


def sandbox_command(unit, package, jre, ipc, files=None, extra=None):
    extra = extra or {}
    memory, cpus, tasks = extra.get("resources", (DEFAULT_MEMORY, DEFAULT_CPUS, DEFAULT_TASKS))
    scope = ["systemd-run", "--user", "--scope", "--quiet", "--unit", unit,
             "-p", f"MemoryMax={memory}M", "-p", f"CPUQuota={cpus * 100}%", "-p", f"TasksMax={tasks}"]
    sandbox = ["bwrap", "--unshare-all", "--unshare-user", "--disable-userns", "--die-with-parent", "--new-session",
               "--cap-drop", "ALL", "--clearenv", "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp",
               "--ro-bind", "/usr/lib", "/usr/lib", "--ro-bind", "/lib", "/lib", "--ro-bind-try", "/lib64", "/lib64",
               "--ro-bind-try", "/etc/ssl/certs", "/etc/ssl/certs",
               "--ro-bind", str(Path(sys.executable).resolve()), "/usr/bin/python3",
               "--ro-bind", str(Path(__file__).resolve()), "/bridge.py",
               "--ro-bind", str(jre), "/jre", "--ro-bind", str(package), "/addon",
               "--bind", str(ipc), "/ipc",
               # Files from settings (a playlist on the server disk): a copy from the server, read-only.
               *(["--ro-bind", str(files), "/files"] if files else []),
               # Tools from the server read-only and library folders writable, under the path the server knows.
               *[arg for name, path in extra.get("tools", []) for arg in ("--ro-bind", str(path), "/tools/" + name)],
               # Tool libraries (for example libblas for ffmpeg on Debian) go through symlinks in /etc/alternatives.
               *(["--ro-bind-try", "/etc/alternatives", "/etc/alternatives"] if extra.get("tools") else []),
               *[arg for inside_path, path in extra.get("folders", []) for arg in ("--bind", str(path), inside_path)],
               # The add-on's own data: the only writable folder outside the libraries; it survives updates.
               *(["--bind", str(extra["data"]), DATA_DIR] if extra.get("data") else []),
               "--chdir", "/tmp", "--",
               "/usr/bin/python3", "-I", "/bridge.py", "--inside"]
    return scope + sandbox


class Host:
    """What the host allows add-ons: tools, writable library folders and a resource cap."""

    def __init__(self, tools=None, folders=None, max_memory=2048, max_cpus=2):
        self.tools = dict(tools or {})
        self.folders = list(folders or [])
        self.max_memory = max_memory
        self.max_cpus = max_cpus

    def folder(self, path):
        """Host folder for a path as the server knows it; only inside an allowed folder, without links."""
        if not isinstance(path, str) or not path.startswith("/") or "\0" in path or len(path) > 1000:
            raise ValueError("Invalid folder")
        clean = os.path.normpath(path)
        for inside_prefix, host_prefix in self.folders:
            if clean == inside_prefix or clean.startswith(inside_prefix.rstrip("/") + "/"):
                target = Path(host_prefix + clean[len(inside_prefix):])
                real = target.resolve()
                base = Path(host_prefix).resolve()
                if real != target or not (real == base or base in real.parents) or not real.is_dir():
                    raise ValueError("Folder not allowed")
                return clean, real
        raise ValueError("Folder not allowed")


def mounts(config, host):
    """Mounts for the sandbox according to the verified add-on configuration."""
    host = host or Host()
    unknown = [name for name in config["tools"] if name not in host.tools]
    if unknown:
        raise ValueError("The tool is not available on the server")
    memory, cpus = config["resources"]
    tasks = DOWNLOAD_TASKS if config["longConnections"] else DEFAULT_TASKS
    return {
        "tools": [(name, host.tools[name]) for name in config["tools"]],
        "folders": [host.folder(path) for path in config["folders"]],
        "resources": (min(memory, host.max_memory), min(cpus, host.max_cpus), tasks),
    }


class Launcher:
    def __init__(self, root, jre, host=None):
        self.root = root
        self.jre = jre
        self.host = host or Host()
        # bubblewrap --die-with-parent watches the thread that started the process.
        # HTTP handling ends with the request, so child processes are managed by a long-lived thread.
        self.lifecycle = ThreadPoolExecutor(max_workers=1, thread_name_prefix="addon-lifecycle")
        self.running = {}

    def invoke(self, command):
        action = command["action"]
        if action not in ACTIONS or not isinstance(command.get("body"), dict):
            raise ValueError("Invalid action")
        config = runtime_config(command)
        name = config["id"]
        package = self.root / "packages" / name / config["hash"]
        if not package.is_dir() or package.is_symlink() or package.parent.is_symlink():
            raise ValueError("Package missing")
        current = self.lifecycle.submit(self._instance, name, config, package).result()
        return current.call("POST", "/v1/" + action, command["body"])

    def _instance(self, name, config, package):
        current = self.running.get(name)
        if current is None or current.worker.poll() is not None or current.config != config:
            self._stop(name)
            current = Running(config, package, self.jre, addon_files(self.root, name), self.host, addon_data(self.root, name))
            self.running[name] = current
        return current

    def stop(self, name):
        self.lifecycle.submit(self._stop, name).result()

    def _stop(self, name):
        current = self.running.pop(name, None)
        if current is not None:
            current.close()

    def close(self):
        try:
            self.lifecycle.submit(self._stop_all).result()
        finally:
            self.lifecycle.shutdown()

    def _stop_all(self):
        for name in list(self.running):
            self._stop(name)


def addon_data(root, name):
    """The add-on data folder `packages/<id>/data`; created on first run. A link is not mounted."""
    folder = root / "packages" / name / "data"
    if folder.parent.is_symlink() or folder.is_symlink() or not folder.parent.is_dir():
        return None
    folder.mkdir(mode=0o700, exist_ok=True)
    return folder if folder.is_dir() else None


def addon_files(root, name):
    """Folder of the add-on's files from the server, or None; neither a link nor anything outside the add-on folder is mounted."""
    files = root / "files" / name
    if files.is_symlink() or files.parent.is_symlink() or not files.is_dir():
        return None
    return files


def endpoint_set(endpoints):
    return frozenset((match[1], int(match[2])) for match in map(ENDPOINT.fullmatch, endpoints))


def runtime_config(command):
    rules = {"id": ID, "hash": HASH, "mainClass": MAIN, "tokenEnv": ENV, "portEnv": ENV, "bindEnv": ENV}
    for key, rule in rules.items():
        if not isinstance(command.get(key), str) or not rule.fullmatch(command[key]):
            raise ValueError("Invalid runtime parameters")
    domains, settings = command["domains"], command["settings"]
    if not isinstance(domains, list) or len(domains) > 16 or not all(DOMAIN.fullmatch(host) for host in domains):
        raise ValueError("Invalid network permission")
    endpoints = command.get("endpoints", [])
    if not isinstance(endpoints, list) or len(endpoints) > MAX_ENDPOINTS or not all(
        isinstance(item, str) and (match := ENDPOINT.fullmatch(item)) and 0 < int(match[2]) < 65536 for item in endpoints
    ):
        raise ValueError("Invalid server address")
    if not isinstance(settings, dict) or len(settings) > 12:
        raise ValueError("Invalid settings")
    for name, value in settings.items():
        if not ENV.fullmatch(name) or name in RESERVED_ENV or name.startswith("LD_"):
            raise ValueError("Invalid setting name")
        if not isinstance(value, str) or "\0" in value or len(value) > MAX_SETTING:
            raise ValueError("Invalid setting value")
    return {key: command[key] for key in [*rules, "domains", "settings"]} | {"endpoints": endpoints} | download_config(command)


def download_config(command):
    """Download permissions; without them the original default sandbox applies."""
    tools, folders = command.get("tools", []), command.get("folders", [])
    if not isinstance(tools, list) or not all(isinstance(t, str) and TOOL.fullmatch(t) for t in tools) or len(set(tools)) != len(tools):
        raise ValueError("Invalid tools")
    if not isinstance(folders, list) or len(folders) > MAX_FOLDERS or not all(isinstance(f, str) for f in folders):
        raise ValueError("Invalid folders")
    resources = command.get("resources", {})
    memory, cpus = resources.get("memory", DEFAULT_MEMORY), resources.get("cpus", DEFAULT_CPUS)
    if not isinstance(memory, int) or not isinstance(cpus, int) or not 128 <= memory <= 8192 or not 1 <= cpus <= 16:
        raise ValueError("Invalid resources")
    long_connections = command.get("longConnections", False) is True
    return {"tools": tools, "folders": sorted(set(folders)), "resources": [memory, cpus], "longConnections": long_connections}


def api_handler(launcher):
    class Api(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            try:
                self.connection.settimeout(CALL_TIMEOUT)
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= MAX_INPUT:
                    raise ValueError("Invalid length")
                body = json.loads(self.rfile.read(length))
                if self.path == "/v1/invoke":
                    result = launcher.invoke(body)
                elif self.path == "/v1/stop" and ID.fullmatch(body["id"]):
                    launcher.stop(body["id"])
                    result = True
                else:
                    raise ValueError("Invalid path")
                self.reply(200, {"result": result})
            except ProviderError as error:
                reply = {"errorCode": str(error)}
                if error.detail:
                    reply["errorMessage"] = error.detail
                self.reply(200, reply)
            except (KeyError, TypeError, ValueError, OSError, http.client.HTTPException, subprocess.SubprocessError):
                self.reply(502, {"error": "The isolated add-on request failed"})

        def reply(self, status, body):
            data = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
    return Api


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", required=True, type=Path)
    parser.add_argument("--java-home", required=True, type=Path)
    parser.add_argument("--tool", action="append", default=[], metavar="NAME=PATH",
                        help="tool for add-ons (ffmpeg, ffprobe, node), for example ffmpeg=/usr/bin/ffmpeg")
    parser.add_argument("--folder", action="append", default=[], metavar="SERVER=HOST",
                        help="library folder add-ons may download into: path as the server knows it = path on the host")
    parser.add_argument("--max-memory", type=int, default=2048, help="add-on memory cap in MiB")
    parser.add_argument("--max-cpus", type=int, default=2, help="add-on CPU core cap")
    args = parser.parse_args()
    host = Host(parse_tools(parser, args.tool), parse_folders(parser, args.folder), args.max_memory, args.max_cpus)
    if os.getuid() == 0 or not all(shutil.which(tool) for tool in ("bwrap", "systemctl", "systemd-run")):
        parser.error("The runner requires an unprivileged user, bubblewrap and user systemd")
    jre = args.java_home.resolve()
    if not (jre / "bin/java").is_file():
        parser.error("JRE 21 has no bin/java")
    root = args.directory.resolve()
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    bind = root / "runtime.sock"
    os.umask(0o077)
    launcher = Launcher(root, jre, host)
    with (root / ".runtime.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if bind.is_socket() and not bind.is_symlink():
            bind.unlink()
        signal.signal(signal.SIGTERM, terminate)
        with UnixServer(str(bind), api_handler(launcher)) as server:
            try:
                server.serve_forever()
            finally:
                launcher.close()
                bind.unlink(missing_ok=True)


def parse_tools(parser, values):
    tools = {}
    for value in values:
        name, _, path = value.partition("=")
        resolved = Path(path).resolve()
        if not TOOL.fullmatch(name) or not resolved.is_file() or not os.access(resolved, os.X_OK):
            parser.error(f"Invalid tool: {value}")
        tools[name] = resolved
    return tools


def parse_folders(parser, values):
    folders = []
    for value in values:
        inside_path, _, host_path = value.partition("=")
        if not inside_path.startswith("/") or not Path(host_path).is_dir() or os.path.normpath(inside_path) != inside_path:
            parser.error(f"Invalid folder: {value}")
        folders.append((inside_path, str(Path(host_path).resolve())))
    return folders


def terminate(*_):
    raise SystemExit(0)


if __name__ == "__main__":
    if sys.argv[1:] == ["--inside"]:
        sys.exit(inside())
    main()
