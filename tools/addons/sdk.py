#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Ondřej Klučka
"""Add-on SDK: developer tools for isolated Lumaframe add-ons.

  sdk.py new ID --name NAME --point live-tv|video-on-demand|downloads [--dir DIR]
      Skeleton of a new add-on: Gradle project, HTTP endpoint with token check, manifest, runtime for publish.py,
      README, a test and Forgejo CI. The skeleton builds and passes its test as generated.
  sdk.py validate MANIFEST_OR_ZIP [--runtime RUNTIME]
      Checks the manifest by the same rules as the server (protocol version, points, domains, settings, pages,
      environment variables, sandbox) and prints every problem at once. Exit code 1 = problems found.
  sdk.py docs MANIFEST
      Markdown documentation of the settings and permissions for the README.
  sdk.py probe URL --token TOKEN [--point live-tv]
      Local test against a running add-on: health, manifest, test and the point's endpoints, with response times.
"""

import argparse
import json
import re
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

# The same limits as the server (server-extensions AddonDescriptor.kt); keep them in sync.
API_VERSIONS = {1, 2, 3}
DOWNLOADS_API = 3
POINTS = {"video-on-demand", "live-tv", "downloads"}
SERVICE_POINTS = POINTS
SETTING_TYPES = {"text", "secret", "boolean", "number", "choice", "url", "urls", "folder"}
ENDPOINT_TYPES = {"url", "urls"}
TOOLS = {"ffmpeg", "ffprobe", "node"}
MAX_DOMAINS, MAX_SETTINGS, MAX_PAGES, MAX_OPTIONS, MAX_TEXT, MAX_ENDPOINTS = 16, 40, 8, 24, 2_000, 2
ID = re.compile(r"^[a-z0-9][a-z0-9-]{1,40}$")
VERSION = re.compile(r"^[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}(?:-[a-zA-Z0-9.]{1,24})?$")
DOMAIN = re.compile(r"^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")
MAIN_CLASS = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+$")
ENV_NAME = re.compile(r"^[A-Z][A-Z0-9_]{2,60}$")
ICON = re.compile(r"^[a-z]{2,20}$")
OPTION = re.compile(r"^[A-Za-z0-9._-]{1,40}$")
PACKAGE_MANIFEST = re.compile(r"lumaframe-addon-[a-z0-9-]+-[0-9][0-9A-Za-z.+-]*/manifest\.json")


def widgets_allowed(points: set) -> set:
    allowed = set()
    if "video-on-demand" in points:
        allowed.add("vod-categories")
    if "live-tv" in points:
        allowed |= {"live-categories", "live-stream"}
    if points - SERVICE_POINTS:
        allowed.add("libraries")
    if "downloads" in points:
        allowed.add("items")
    return allowed


def text(value) -> bool:
    return isinstance(value, str) and value.strip() != "" and len(value) <= MAX_TEXT


def labels(value) -> bool:
    return isinstance(value, dict) and len(value) > 0 and all(isinstance(v, str) and len(v) <= MAX_TEXT for v in value.values())


def check_setting(setting: dict, page_ids: set, problems: list, where: str, env_required: bool = True):
    key = setting.get("key", "?")
    kind = setting.get("type")
    if not isinstance(key, str) or not ID.match(key):
        problems.append(f"{where}: key {key!r} must match {ID.pattern}")
    if kind not in SETTING_TYPES:
        problems.append(f"{where} {key}: unknown type {kind!r} (known: {', '.join(sorted(SETTING_TYPES))})")
    if env_required and not ENV_NAME.match(str(setting.get("env", ""))):
        problems.append(f"{where} {key}: env must match {ENV_NAME.pattern}")
    options = setting.get("options", [])
    if len(options) > MAX_OPTIONS or (kind == "choice") != bool(options):
        problems.append(f"{where} {key}: options are required for choice only (at most {MAX_OPTIONS})")
    for option in options:
        if not OPTION.match(str(option.get("value", ""))):
            problems.append(f"{where} {key}: option value {option.get('value')!r} must match {OPTION.pattern}")
    default = setting.get("default")
    if default is not None:
        if kind == "secret":
            problems.append(f"{where} {key}: a secret cannot have a default")
        if kind == "choice" and default not in [o.get("value") for o in options]:
            problems.append(f"{where} {key}: the default {default!r} is not one of the options")
        if kind == "boolean" and default not in ("true", "false"):
            problems.append(f"{where} {key}: a boolean default must be \"true\" or \"false\"")
        if kind == "number" and not re.fullmatch(r"-?[0-9]+", str(default)):
            problems.append(f"{where} {key}: a number default must be a whole number")
    page = setting.get("page")
    if page_ids and page not in page_ids:
        problems.append(f"{where} {key}: page {page!r} is not declared in pages")
    if not page_ids and page is not None:
        problems.append(f"{where} {key}: page {page!r} without declared pages")
    if not labels(setting.get("label")):
        problems.append(f"{where} {key}: label in cs and en is missing")


def check_pages(manifest: dict, points: set, problems: list) -> set:
    pages = manifest.get("pages", [])
    ids = [p.get("id") for p in pages]
    if len(pages) > MAX_PAGES or len(set(ids)) != len(ids):
        problems.append(f"pages: at most {MAX_PAGES}, each id once")
    allowed = widgets_allowed(points)
    for page in pages:
        if not ID.match(str(page.get("id", ""))):
            problems.append(f"page {page.get('id')!r}: id must match {ID.pattern}")
        if not labels(page.get("label")):
            problems.append(f"page {page.get('id')}: label is missing")
        if "icon" in page and not ICON.match(str(page["icon"])):
            problems.append(f"page {page.get('id')}: icon must match {ICON.pattern}")
        for widget in page.get("widgets", []):
            if widget not in allowed:
                problems.append(f"page {page.get('id')}: widget {widget!r} is not allowed for points {sorted(points)}")
    return set(ids)


def check_runtime(manifest: dict, runtime: dict, problems: list):
    api = runtime.get("apiVersion", manifest.get("apiVersion"))
    if api not in API_VERSIONS:
        problems.append(f"apiVersion must be one of {sorted(API_VERSIONS)}")
        return
    points = set(manifest.get("points", []))
    if api == 1 and points != {"video-on-demand"}:
        problems.append("apiVersion 1 supports only the video-on-demand point")
    if "downloads" in points and api != DOWNLOADS_API:
        problems.append(f"the downloads point needs apiVersion {DOWNLOADS_API}")
    settings = manifest.get("settings", [])
    endpoints = [s for s in settings if s.get("type") in ENDPOINT_TYPES]
    if len(endpoints) > MAX_ENDPOINTS or (api == 1 and endpoints):
        problems.append(f"at most {MAX_ENDPOINTS} url/urls settings, none with apiVersion 1")
    if manifest.get("publicStreams") is True and (api == 1 or "live-tv" not in points):
        problems.append("publicStreams needs the live-tv point and apiVersion 2 or higher")
    wildcard = [d for d in manifest.get("domains", []) if d.startswith("*.")]
    if wildcard and api != DOWNLOADS_API:
        problems.append(f"wildcard domains need apiVersion {DOWNLOADS_API}")
    tools, resources = runtime.get("tools", manifest.get("tools", [])), runtime.get("resources", manifest.get("resources"))
    if (tools or resources) and "downloads" not in points:
        problems.append("tools and resources are only for download add-ons")
    if any(t not in TOOLS for t in tools):
        problems.append(f"tools may be only {sorted(TOOLS)}")
    run = runtime.get("runtime", {})
    if not MAIN_CLASS.match(str(run.get("mainClass", ""))):
        problems.append("runtime.mainClass must be a fully qualified class name")
    prefix = str(run.get("envPrefix", ""))
    if not ENV_NAME.match(prefix):
        problems.append(f"runtime.envPrefix must match {ENV_NAME.pattern}")
    names = [run.get(k) for k in ("tokenEnv", "portEnv", "bindEnv")] + [s.get("env") for s in settings]
    if any(not ENV_NAME.match(str(n or "")) for n in names):
        problems.append("runtime tokenEnv, portEnv and bindEnv must be environment variable names")
    elif len(set(names)) != len(names) or not all(n.startswith(prefix + "_") for n in names):
        problems.append(f"all environment variables must be different and start with {prefix}_")


def validate(manifest: dict, runtime: dict | None = None) -> list:
    """Every problem of the manifest (and of the runtime for publish.py, when given) as a readable sentence."""
    problems = []
    for key, pattern in (("id", ID), ("version", VERSION)):
        if not isinstance(manifest.get(key), str) or not pattern.match(manifest[key]):
            problems.append(f"{key} must match {pattern.pattern}")
    for key in ("name", "author", "license"):
        if not text(manifest.get(key)):
            problems.append(f"{key} is required")
    if not str(manifest.get("homepage", "https://")).startswith("https://"):
        problems.append("homepage must be an https:// address")
    if not labels(manifest.get("description")):
        problems.append("description in cs and en is required")
    points = set(manifest.get("points", []))
    if not points or points - POINTS:
        problems.append(f"points must be some of {sorted(POINTS)}")
    domains = manifest.get("domains", [])
    if len(domains) > MAX_DOMAINS:
        problems.append(f"at most {MAX_DOMAINS} domains")
    for domain in domains:
        plain = domain[2:] if domain.startswith("*.") else domain
        if len(plain) > 253 or not DOMAIN.match(plain) or not any(c.isalpha() for c in plain):
            problems.append(f"domain {domain!r} is not a lower-case host name")
    page_ids = check_pages(manifest, points, problems)
    settings = manifest.get("settings", [])
    keys = [s.get("key") for s in settings]
    if len(settings) > MAX_SETTINGS or len(set(keys)) != len(keys):
        problems.append(f"settings: at most {MAX_SETTINGS}, each key once")
    for setting in settings:
        check_setting(setting, page_ids, problems, "setting")
        if setting.get("type") == "folder":
            problems.append(f"setting {setting.get('key')}: folder is only for item settings of download add-ons")
    if runtime is not None:
        check_runtime(manifest, runtime, problems)
    return problems


def read_manifest(path: Path) -> dict:
    if path.suffix == ".zip":
        with zipfile.ZipFile(path) as archive:
            names = [n for n in archive.namelist() if PACKAGE_MANIFEST.fullmatch(n)]
            if len(names) != 1:
                raise ValueError("the package must contain exactly one lumaframe-addon-<id>-<version>/manifest.json")
            return json.loads(archive.read(names[0]))
    return json.loads(path.read_text(encoding="utf-8"))


def docs(manifest: dict) -> str:
    """Settings and permissions of the add-on as Markdown."""
    lines = ["## Settings", "", "| Variable | Type | Default | Description |", "|---|---|---|---|"]
    for s in manifest.get("settings", []):
        label = s.get("label", {})
        required = " (required)" if s.get("required") in (True, "true") else ""
        default = s.get("default", "")
        lines.append(f"| `{s.get('env', '')}` | {s.get('type')}{required} | {default} | {label.get('en') or label.get('cs', '')} |")
    lines += ["", "## Permissions", ""]
    domains = manifest.get("domains", [])
    lines.append("- Network: " + (", ".join(f"`{d}`" for d in domains) if domains else "no fixed domains"))
    endpoints = [s.get("key") for s in manifest.get("settings", []) if s.get("type") in ENDPOINT_TYPES]
    if endpoints:
        lines.append("- Addresses from the settings: " + ", ".join(f"`{k}`" for k in endpoints))
    if manifest.get("publicStreams") is True:
        lines.append("- Streams from public addresses (`publicStreams`); addresses in the local network are refused")
    for tool in manifest.get("tools", []):
        lines.append(f"- Server tool `{tool}` (read-only)")
    if "downloads" in manifest.get("points", []):
        lines.append("- Writes into library folders chosen by the administrator")
    return "\n".join(lines) + "\n"


def probe(url: str, token: str, point: str) -> list:
    """Calls the add-on's endpoints and returns (endpoint, status, milliseconds, note)."""
    calls = [("GET", "/health", None), ("GET", "/v1/manifest", None), ("POST", "/v1/test", {})]
    if point == "live-tv":
        calls += [("POST", "/v1/categories", {})]
    elif point == "video-on-demand":
        calls += [("POST", "/v1/categories", {})]
    results = []
    for method, path, body in calls:
        request = urllib.request.Request(url.rstrip("/") + path, method=method, data=None if body is None else json.dumps(body).encode())
        request.add_header("Authorization", "Bearer " + token)
        request.add_header("Content-Type", "application/json")
        started = time.monotonic()
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                payload = response.read()
                status, note = response.status, f"{len(payload)} B"
        except urllib.error.HTTPError as e:
            status, note = e.code, e.read()[:200].decode(errors="replace")
        except (urllib.error.URLError, TimeoutError) as e:
            status, note = 0, str(e)
        results.append((path, status, round((time.monotonic() - started) * 1000), note))
        if path == "/v1/categories" and status == 200 and point == "live-tv":
            categories = json.loads(payload)
            if categories:
                results.extend(probe_channels(url, token, categories[0]["id"]))
    return results


def probe_channels(url: str, token: str, category: str) -> list:
    request = urllib.request.Request(url.rstrip("/") + "/v1/channels", method="POST",
                                     data=json.dumps({"categoryId": category, "offset": 0, "limit": 50}).encode())
    request.add_header("Authorization", "Bearer " + token)
    request.add_header("Content-Type", "application/json")
    started = time.monotonic()
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            page = json.loads(response.read())
            return [("/v1/channels", response.status, round((time.monotonic() - started) * 1000), f"{page.get('total')} channels")]
    except urllib.error.HTTPError as e:
        return [("/v1/channels", e.code, round((time.monotonic() - started) * 1000), "")]


def class_name(addon_id: str) -> str:
    return "".join(part.capitalize() for part in addon_id.split("-"))


def package_name(addon_id: str) -> str:
    return "cz.klucon.lumaframe.addon." + addon_id.replace("-", "")


def skeleton(addon_id: str, name: str, point: str) -> dict:
    """Files of a new add-on: path → content."""
    pkg = package_name(addon_id)
    prefix = addon_id.replace("-", "_").upper()
    api = DOWNLOADS_API if point == "downloads" else 2
    manifest = {
        "id": addon_id, "name": name, "version": "0.1.0", "author": "", "license": "AGPL-3.0-or-later",
        "homepage": f"https://github.com/klucon/lumaframe-addons",
        "icon": "tv" if point == "live-tv" else "film",
        "description": {"cs": f"{name} pro Lumaframe.", "en": f"{name} for Lumaframe."},
        "points": [point], "libraryTypes": [], "domains": [],
        "settings": [{"key": "address", "env": f"{prefix}_ADDRESS", "type": "url", "required": True,
                      "label": {"cs": "Adresa poskytovatele", "en": "Provider address"}}],
    }
    runtime = {"apiVersion": api, "runtime": {"mainClass": f"{pkg}.MainKt", "tokenEnv": f"{prefix}_ADDON_TOKEN",
                                              "portEnv": f"{prefix}_PORT", "bindEnv": f"{prefix}_BIND", "envPrefix": prefix}}
    endpoints = {
        "live-tv": ['"/v1/categories" -> "[]"', '"/v1/channels" -> """{"total":0,"items":[]}"""'],
        "video-on-demand": ['"/v1/categories" -> "[]"'],
        "downloads": ['"/v1/items" -> "[]"'],
    }[point]
    main = f'''/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package {pkg}

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest

/** {name}: an isolated Lumaframe add-on. The server starts it and talks to it with a token over HTTP. */
fun main() {{
    val token = requireNotNull(System.getenv("{prefix}_ADDON_TOKEN")?.takeIf {{ it.length >= 32 }}) {{ "Set {prefix}_ADDON_TOKEN" }}
    val server = HttpServer.create(InetSocketAddress(System.getenv("{prefix}_BIND") ?: "127.0.0.1", System.getenv("{prefix}_PORT")?.toIntOrNull() ?: 0), 0)
    server.createContext("/", Addon(token)::handle)
    server.start()
    println("{name} listens on port ${{server.address.port}}")
}}

class Addon(
    token: String,
) {{
    private val authorization = "Bearer $token".toByteArray()
    private val manifest = checkNotNull(javaClass.getResourceAsStream("/manifest.json")).bufferedReader().use {{ it.readText() }}

    fun handle(exchange: HttpExchange) {{
        exchange.use {{
            val presented = exchange.requestHeaders.getFirst("Authorization")?.toByteArray() ?: byteArrayOf()
            val path = exchange.requestURI.path
            val (status, body) =
                when {{
                    path == "/health" -> 200 to """{{"status":"ok"}}"""
                    path == "/v1/manifest" -> 200 to manifest
                    !MessageDigest.isEqual(authorization, presented) -> 401 to """{{"error":"A valid add-on token is required"}}"""
                    else -> dispatch(path)?.let {{ 200 to it }} ?: (404 to """{{"error":"Unknown endpoint"}}""")
                }}
            val bytes = body.toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
        }}
    }}

    fun dispatch(path: String): String? =
        when (path) {{
            "/v1/test" -> """{{"status":"ok"}}"""
            {chr(10).join("            " + e if i else e for i, e in enumerate(endpoints))}
            else -> null
        }}
}}
'''
    test = f'''package {pkg}

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AddonTest {{
    private val addon = Addon("x".repeat(32))

    @Test
    fun endpoints() {{
        assertEquals("""{{"status":"ok"}}""", addon.dispatch("/v1/test"))
        assertNull(addon.dispatch("/v1/unknown"))
    }}
}}
'''
    build = f'''plugins {{
    application
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
}}

group = "cz.klucon.lumaframe.addon"
version = "0.1.0"

kotlin {{ jvmToolchain(21) }}

application {{ mainClass.set("{pkg}.MainKt") }}

dependencies {{
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}}

tasks.test {{ useJUnitPlatform() }}

distributions.main {{
    contents {{
        from("README.md", "src/main/resources/manifest.json")
    }}
}}
'''
    settings = f'''pluginManagement {{ repositories {{ gradlePluginPortal(); mavenCentral() }} }}
dependencyResolutionManagement {{ repositories {{ mavenCentral() }} }}
rootProject.name = "lumaframe-addon-{addon_id}"
'''
    readme = f"# {name}\n\nIsolated Lumaframe add-on (point `{point}`).\n\n" + docs(manifest) + \
        "\n## Development\n\n```sh\n./gradlew build\npython3 tools/addons/sdk.py validate src/main/resources/manifest.json --runtime runtime.json\n```\n"
    ci = f'''name: ci
on: [push, pull_request]
jobs:
  build:
    runs-on: docker
    steps:
      - uses: actions/checkout@v4
      - run: ./gradlew --no-daemon --console=plain build
      - uses: forgejo/upload-artifact@v4
        with:
          name: {addon_id}
          path: build/distributions/lumaframe-addon-{addon_id}-*.zip
'''
    path = pkg.replace(".", "/")
    return {
        "settings.gradle.kts": settings, "build.gradle.kts": build, "README.md": readme, ".forgejo/workflows/ci.yml": ci,
        ".gitignore": ".gradle/\n.kotlin/\nbuild/\n.env\n",
        "runtime.json": json.dumps(runtime, indent=2) + "\n",
        "src/main/resources/manifest.json": json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        f"src/main/kotlin/{path}/Main.kt": main, f"src/test/kotlin/{path}/AddonTest.kt": test,
    }


def copy_wrapper(target: Path):
    """The Gradle wrapper of this repository, so the new add-on builds without an installed Gradle."""
    root = Path(__file__).resolve().parents[2]
    for relative in ("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties"):
        source = root / relative
        if source.is_file():
            (target / relative).parent.mkdir(parents=True, exist_ok=True)
            (target / relative).write_bytes(source.read_bytes())
            (target / relative).chmod(source.stat().st_mode)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Lumaframe add-on SDK")
    commands = parser.add_subparsers(dest="command", required=True)
    new = commands.add_parser("new", help="skeleton of a new add-on")
    new.add_argument("id")
    new.add_argument("--name", required=True)
    new.add_argument("--point", choices=sorted(POINTS), required=True)
    new.add_argument("--dir", type=Path)
    check = commands.add_parser("validate", help="check a manifest or package")
    check.add_argument("manifest", type=Path)
    check.add_argument("--runtime", type=Path)
    doc = commands.add_parser("docs", help="Markdown documentation of settings and permissions")
    doc.add_argument("manifest", type=Path)
    run = commands.add_parser("probe", help="call a running add-on")
    run.add_argument("url")
    run.add_argument("--token", required=True)
    run.add_argument("--point", choices=sorted(POINTS), default="live-tv")
    args = parser.parse_args(argv)

    if args.command == "new":
        if not ID.match(args.id):
            print(f"The id must match {ID.pattern}", file=sys.stderr)
            return 2
        target = args.dir or Path(f"lumaframe-addon-{args.id}")
        if target.exists() and any(target.iterdir()):
            print(f"{target} already exists and is not empty", file=sys.stderr)
            return 2
        for relative, content in skeleton(args.id, args.name, args.point).items():
            file = target / relative
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(content, encoding="utf-8")
        copy_wrapper(target)
        print(f"Created {target}; fill in author, domains and settings, then: ./gradlew build")
        return 0
    if args.command == "validate":
        try:
            manifest = read_manifest(args.manifest)
            runtime = json.loads(args.runtime.read_text(encoding="utf-8")) if args.runtime else None
        except (OSError, ValueError) as e:
            print(f"Cannot read: {e}", file=sys.stderr)
            return 2
        problems = validate(manifest, runtime)
        for problem in problems:
            print("✗ " + problem)
        print("✓ The manifest is valid" if not problems else f"{len(problems)} problem(s)")
        return 1 if problems else 0
    if args.command == "docs":
        print(docs(read_manifest(args.manifest)), end="")
        return 0
    failed = False
    for path, status, millis, note in probe(args.url, args.token, args.point):
        failed |= status != 200
        print(f"{'✓' if status == 200 else '✗'} {path:<16} {status:>3} {millis:>6} ms  {note}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
