#!/usr/bin/env python3
"""End-to-end Paper 1.21.11 integration test for the embedded web hosting plugin.

Starts a real Paper server with the built plugin and a temporary plugins/CobblemonPaper
directory, then verifies:
- simultaneous local (127.0.0.1) and public (0.0.0.0) HTTPS listeners
- static hosting: html/css/js/images/fonts, gzip, range, ETag
- TLS with a PEM certificate/key pair from tls/
- domain validation and HTTP -> HTTPS / canonical redirect
- real PHP execution through php-cgi FastCGI (GET and POST) on both listeners
- embedded reverse proxy HTTP forwarding on both listeners
- live file watcher updates without restarting Paper on both listeners
- concurrent requests to both listeners
- graceful shutdown of both listeners when Paper stops
- legacy config-version 3 web.yml (web.host/web.port) migration to web.public.*
- plain HTTP access via the default local listener and the public listener
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import gzip
import http.client
import http.server
import os
from pathlib import Path
import queue
import shutil
import socket
import ssl
import subprocess
import sys
import threading
import time

PAPER_URL = (
    "https://fill-data.papermc.io/v1/objects/"
    "2b1e11c038d4ea44d7932c3bbd00c41b120f7e5b7824dd008fdc4dd18e5e8db1/"
    "paper-1.21.11-133.jar"
)
WORK_DIR = Path("/tmp/cobblemonpaper-integration")
PLUGIN_JAR = Path("build/libs/CobblemonPaper-1.0.0.jar")


def log(message: str) -> None:
    print(f"[integration] {message}", flush=True)


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def find_php_cgi() -> str:
    for name in ("php-cgi", "php-cgi8.4", "php-cgi8.3", "php-cgi8.2", "php-cgi8.1"):
        found = shutil.which(name)
        if found:
            return found
    matches = sorted(Path("/usr/bin").glob("php-cgi*"))
    if matches:
        return str(matches[0])
    raise RuntimeError("php-cgi is not installed; install php-cgi before running this integration test")


def write_certificate(tls_dir: Path) -> None:
    if not shutil.which("openssl"):
        raise RuntimeError("openssl is required to generate the test TLS certificate")
    tls_dir.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-keyout", str(tls_dir / "privkey.pem"),
            "-out", str(tls_dir / "fullchain.pem"),
            "-days", "2",
            "-subj", "/CN=example.com",
        ],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def request(
    scheme: str,
    port: int,
    path: str,
    host: str,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    body: bytes | None = None,
    timeout: float = 10.0,
) -> tuple[int, dict[str, list[str]], bytes]:
    if scheme == "https":
        context = ssl._create_unverified_context()
        conn: http.client.HTTPConnection = http.client.HTTPSConnection("127.0.0.1", port, timeout=timeout, context=context)
    else:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        conn.putrequest(method, path, skip_host=True, skip_accept_encoding=True)
        conn.putheader("Host", host)
        for name, value in (headers or {}).items():
            conn.putheader(name, value)
        if body is not None:
            conn.putheader("Content-Length", str(len(body)))
        conn.endheaders(body if body is not None else None)
        response = conn.getresponse()
        data = response.read()
        response_headers: dict[str, list[str]] = {}
        for name, value in response.getheaders():
            response_headers.setdefault(name.lower(), []).append(value)
        return response.status, response_headers, data
    finally:
        conn.close()


def wait_for(timeout: float, description: str, predicate):
    deadline = time.time() + timeout
    last_error: str | None = None
    while time.time() < deadline:
        try:
            result = predicate()
            if result:
                return result
        except Exception as exc:  # connection refused while the server starts
            last_error = f"{type(exc).__name__}: {exc}"
        time.sleep(0.5)
    raise AssertionError(f"Timed out waiting for {description}; last error={last_error}")


class UpstreamHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self) -> None:  # noqa: N802
        if self.path in ("/", "/index.html"):
            body = b"UPSTREAM_OK"
        elif self.path == "/info.txt":
            body = b"UPSTREAM_INFO"
        else:
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("X-Upstream-Test", "yes")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt: str, *args) -> None:
        pass


def start_upstream(port: int) -> tuple[http.server.ThreadingHTTPServer, threading.Thread]:
    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), UpstreamHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, thread


def create_site(
    config_dir: Path,
    local_port: int,
    public_port: int,
    redirect_port: int,
    upstream_port: int,
    php_cgi: str,
) -> None:
    web = config_dir / "web"
    (web / "assets" / "fonts").mkdir(parents=True, exist_ok=True)
    (config_dir / "tls").mkdir(parents=True, exist_ok=True)
    (web / "index.html").write_text(
        "<!doctype html><html><head><title>Integration</title></head>"
        "<body><h1>STATIC_OK</h1></body></html>\n",
        encoding="utf-8",
    )
    (web / "404.html").write_text("CUSTOM_404_MARKER\n", encoding="utf-8")
    (web / "assets" / "fonts" / "test.woff2").write_bytes(b"wOF2-test-font-bytes")
    (web / "test.php").write_text(
        "<?php\n"
        "header('Content-Type: text/plain; charset=utf-8');\n"
        "$method = $_SERVER['REQUEST_METHOD'] ?? '?';\n"
        "if ($method === 'POST') {\n"
        "    echo 'PHP_POST:' . ($_POST['name'] ?? 'none') . ':' . (2 + 2);\n"
        "} else {\n"
        "    echo 'PHP_OK:' . $method . ':' . (2 + 2);\n"
        "}\n",
        encoding="utf-8",
    )
    write_certificate(config_dir / "tls")
    (config_dir / "web.yml").write_text(
        f"""config-version: 4

web:
  enabled: true
  local:
    enabled: true
    host: "127.0.0.1"
    port: {local_port}
  public:
    enabled: true
    host: "0.0.0.0"
    port: {public_port}
  domain:
    enabled: true
    hostname: "example.com"
    canonical-url: "https://example.com:{public_port}"
    allowed-hosts: []
    redirect-to-canonical: true
    allow-localhost: true
  ssl:
    enabled: true
    mode: "certificate"
    auto-detect: true
    certificate: "tls/fullchain.pem"
    private-key: "tls/privkey.pem"
    redirect-http-to-https: true
    redirect-port: {redirect_port}
    protocols: ["TLSv1.3", "TLSv1.2"]
  reverse-proxy:
    trust-forwarded-headers: false
    trusted-proxies: []
  proxy:
    enabled: true
    health-check-interval-seconds: 30
    connect-timeout-seconds: 5
    request-timeout-seconds: 30
    max-body-bytes: 8388608
    routes:
      - host: "example.com"
        path-prefix: "/proxy"
        upstream: "http://127.0.0.1:{upstream_port}"
        websocket: true
        preserve-host: true
        strip-prefix: true
      - host: "127.0.0.1"
        path-prefix: "/proxy"
        upstream: "http://127.0.0.1:{upstream_port}"
        websocket: false
        preserve-host: true
        strip-prefix: true
  php:
    enabled: true
    executable: "{php_cgi}"
    auto-detect: true
    mode: "auto"
    cgi-mode: "php-cgi"
    timeout-seconds: 30
    memory-limit: "128M"
    max-execution-time: 30
    display-errors: false
    log-errors: true
    workers: 2
    max-body-bytes: 8388608
  security:
    rate-limit: 1000
    max-request-size: 10485760
    max-upload-size: 5242880
  static-files:
    enabled: true
    cache: true
    gzip: true
    cache-max-age-seconds: 300
    gzip-min-bytes: 1024
    max-age-html-seconds: 0
server:
  worker-threads: 4
  request-timeout-seconds: 30
""",
        encoding="utf-8",
    )


def write_legacy_http_config(config_dir: Path, public_port: int, php_cgi: str) -> None:
    """Pre-4 web.yml with only legacy web.host/web.port and plain HTTP."""
    (config_dir / "web.yml").write_text(
        f"""config-version: 3

web:
  enabled: true
  host: "0.0.0.0"
  port: {public_port}
  domain:
    enabled: true
    hostname: "example.com"
    canonical-url: ""
    allowed-hosts: []
    redirect-to-canonical: false
    allow-localhost: true
  ssl:
    enabled: false
    mode: "certificate"
    auto-detect: true
    certificate: "tls/fullchain.pem"
    private-key: "tls/privkey.pem"
    redirect-http-to-https: false
    redirect-port: 80
    protocols: ["TLSv1.3", "TLSv1.2"]
  reverse-proxy:
    trust-forwarded-headers: false
    trusted-proxies: []
  proxy:
    enabled: false
    routes: []
  php:
    enabled: true
    executable: "{php_cgi}"
    auto-detect: true
    mode: "auto"
    cgi-mode: "php-cgi"
    timeout-seconds: 30
    memory-limit: "128M"
    max-execution-time: 30
    display-errors: false
    log-errors: true
    workers: 2
    max-body-bytes: 8388608
  security:
    rate-limit: 1000
    max-request-size: 10485760
    max-upload-size: 5242880
  static-files:
    enabled: true
    cache: true
    gzip: true
    cache-max-age-seconds: 300
    gzip-min-bytes: 1024
    max-age-html-seconds: 0
server:
  worker-threads: 4
  request-timeout-seconds: 30
""",
        encoding="utf-8",
    )


def launch_paper(work_dir: Path):
    process = subprocess.Popen(
        ["java", "-Xms512M", "-Xmx1G", "-jar", "paper.jar", "--nogui"],
        cwd=work_dir,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    lines: list[str] = []
    paper_queue: queue.Queue[str | None] = queue.Queue()

    def reader() -> None:
        assert process.stdout is not None
        for line in process.stdout:
            paper_queue.put(line.rstrip("\n"))
        paper_queue.put(None)

    threading.Thread(target=reader, daemon=True).start()
    server_ready = threading.Event()

    def pump_paper() -> None:
        while True:
            try:
                line = paper_queue.get_nowait()
            except queue.Empty:
                return
            if line is None:
                return
            lines.append(line)
            if "Done (" in line:
                server_ready.set()

    return process, lines, pump_paper, server_ready


def wait_paper_ready(process, pump_paper, server_ready) -> None:
    deadline = time.time() + 180
    while time.time() < deadline and not server_ready.is_set():
        pump_paper()
        if process.poll() is not None:
            break
        time.sleep(0.1)
    if not server_ready.is_set():
        raise AssertionError("Paper 1.21.11 did not finish startup")


def stop_paper(process, pump_paper) -> None:
    if process.stdin is not None:
        try:
            process.stdin.write("stop\n")
            process.stdin.flush()
        except Exception:
            pass
    try:
        process.wait(timeout=60)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=15)
    pump_paper()


def run() -> int:
    if not PLUGIN_JAR.is_file():
        print(f"ERROR: missing plugin JAR {PLUGIN_JAR}", file=sys.stderr)
        return 1
    php_cgi = find_php_cgi()
    log(f"Using PHP-CGI: {php_cgi}")

    if WORK_DIR.exists():
        shutil.rmtree(WORK_DIR)
    (WORK_DIR / "plugins").mkdir(parents=True)

    used_ports: set[int] = set()

    def unique_port() -> int:
        while True:
            port = free_port()
            if port not in used_ports and port != 8081:  # 8081 is the default local port used in phase 2
                used_ports.add(port)
                return port

    local_port = unique_port()
    public_port = unique_port()
    redirect_port = unique_port()
    upstream_port = unique_port()
    paper_port = unique_port()
    http_public_port = unique_port()

    paper_jar = WORK_DIR / "paper.jar"
    log("Downloading Paper 1.21.11 build 133")
    subprocess.run(
        [
            "curl", "-fsSL", "--retry", "3", "--retry-delay", "2",
            "-A",
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "-o", str(paper_jar), PAPER_URL,
        ],
        check=True,
    )
    if paper_jar.stat().st_size < 10_000_000:
        raise RuntimeError(f"Paper download is too small: {paper_jar.stat().st_size} bytes")

    shutil.copy2(PLUGIN_JAR, WORK_DIR / "plugins" / "CobblemonPaper.jar")
    config_dir = WORK_DIR / "plugins" / "CobblemonPaper"
    create_site(config_dir, local_port, public_port, redirect_port, upstream_port, php_cgi)

    (WORK_DIR / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (WORK_DIR / "server.properties").write_text(
        "\n".join(
            [
                f"server-port={paper_port}",
                "online-mode=false",
                "level-name=world",
                "level-type=minecraft:flat",
                "generate-structures=false",
                "spawn-npcs=false",
                "spawn-animals=false",
                "spawn-monsters=false",
                "allow-nether=false",
                "spawn-protection=0",
                "max-players=1",
                "view-distance=2",
                "simulation-distance=2",
                "motd=CobblemonPaper integration",
                "",
            ]
        ),
        encoding="utf-8",
    )

    upstream_server, upstream_thread = start_upstream(upstream_port)
    log(
        f"Ports: local={local_port}, public={public_port}, redirect={redirect_port}, "
        f"proxy-upstream={upstream_port}, paper={paper_port}, legacy-http-public={http_public_port}"
    )
    process = None
    lines: list[str] = []
    failure: str | None = None
    try:
        process, lines, pump_paper, server_ready = launch_paper(WORK_DIR)
        wait_paper_ready(process, pump_paper, server_ready)

        host = f"example.com:{public_port}"
        local_host = f"127.0.0.1:{local_port}"

        def public_request(path: str, host_header: str = host, headers: dict[str, str] | None = None,
                           method: str = "GET", body: bytes | None = None):
            return request("https", public_port, path, host_header, method, headers, body)

        def local_request(path: str, host_header: str = local_host, headers: dict[str, str] | None = None,
                          method: str = "GET", body: bytes | None = None):
            return request("https", local_port, path, host_header, method, headers, body)

        def both_https_static() -> bool:
            s1, _, b1 = public_request("/")
            s2, _, b2 = local_request("/")
            return s1 == 200 and b"STATIC_OK" in b1 and s2 == 200 and b"STATIC_OK" in b2

        wait_for(60, "plugin local and public HTTPS listeners and static index.html", both_https_static)
        log("Local and public HTTPS listeners are serving the same static site")

        # Static hosting and MIME types on the public listener.
        status, headers, body = public_request("/")
        assert status == 200 and b"STATIC_OK" in body, (status, body[:200])
        assert headers.get("content-type", [""])[0].startswith("text/html")
        for path, expected_type in (
            ("/assets/css/app.css", "text/css"),
            ("/assets/js/bootstrap.bundle.min.js", "text/javascript"),
            ("/assets/images/logo.svg", "image/svg+xml"),
            ("/assets/fonts/test.woff2", "font/woff2"),
        ):
            status, hdrs, data = public_request(path)
            assert status == 200 and data, f"public static {path} failed: {status}"
            assert hdrs.get("content-type", [""])[0].startswith(expected_type), (path, hdrs.get("content-type"))
        log("Public listener static HTML/CSS/JS/SVG/font hosting is OK")

        # The local listener serves the same site through the same static handler.
        status, headers, body = local_request("/")
        assert status == 200 and b"STATIC_OK" in body, (status, body[:200])
        assert headers.get("content-type", [""])[0].startswith("text/html")
        for path, expected_type in (
            ("/assets/css/app.css", "text/css"),
            ("/assets/js/bootstrap.bundle.min.js", "text/javascript"),
            ("/assets/images/logo.svg", "image/svg+xml"),
            ("/assets/fonts/test.woff2", "font/woff2"),
        ):
            status, hdrs, data = local_request(path)
            assert status == 200 and data, f"local static {path} failed: {status}"
            assert hdrs.get("content-type", [""])[0].startswith(expected_type), (path, hdrs.get("content-type"))
        log("Local listener static HTML/CSS/JS/SVG/font hosting is OK")

        # User 404 page on both listeners.
        status, _, body = public_request("/missing-page")
        assert status == 404 and b"CUSTOM_404_MARKER" in body, (status, body[:200])
        status, _, body = local_request("/missing-page")
        assert status == 404 and b"CUSTOM_404_MARKER" in body, (status, body[:200])

        # Gzip, range and ETag/304 on both listeners.
        for label, req in (("public", public_request), ("local", local_request)):
            status, _, raw_css = req("/assets/css/bootstrap.min.css")
            assert status == 200 and len(raw_css) > 1024, (label, status)
            status, hdrs, gz_body = req(
                "/assets/css/bootstrap.min.css", headers={"Accept-Encoding": "gzip"}
            )
            assert status == 200, (label, status)
            assert hdrs.get("content-encoding", [""])[0].lower() == "gzip", (label, hdrs.get("content-encoding"))
            assert gzip.decompress(gz_body) == raw_css, f"{label} gzip body does not match the static file"
            etag = hdrs.get("etag", [""])[0]
            assert etag, f"{label} ETag header missing"
            status, _, _ = req("/assets/css/bootstrap.min.css", headers={"If-None-Match": etag})
            assert status == 304, f"{label} conditional request returned {status}"
            status, hdrs, range_body = req("/assets/css/bootstrap.min.css", headers={"Range": "bytes=0-9"})
            assert status == 206 and len(range_body) == 10, (label, status, len(range_body))
            assert hdrs.get("content-range", [""])[0].startswith("bytes 0-9/"), (label, hdrs.get("content-range"))
        log("Gzip, Range and ETag/304 are OK on both listeners")

        # Real PHP through php-cgi FastCGI on both listeners.
        def php_ready_both() -> bool:
            s1, _, b1 = public_request("/test.php")
            s2, _, b2 = local_request("/test.php")
            return (
                s1 == 200 and b1.strip() == b"PHP_OK:GET:4"
                and s2 == 200 and b2.strip() == b"PHP_OK:GET:4"
            )

        wait_for(45, "PHP-CGI FastCGI execution on both listeners", php_ready_both)
        for label, req in (("public", public_request), ("local", local_request)):
            status, hdrs, body = req("/test.php")
            assert status == 200 and body.strip() == b"PHP_OK:GET:4", (label, status, body[:200])
            assert hdrs.get("content-type", [""])[0].startswith("text/plain"), (label, hdrs.get("content-type"))
            status, _, body = req(
                "/test.php",
                headers={"Content-Type": "application/x-www-form-urlencoded"},
                method="POST",
                body=b"name=world",
            )
            assert status == 200 and body.strip() == b"PHP_POST:world:4", (label, status, body[:200])
        log("PHP GET and POST through php-cgi FastCGI are OK on both listeners")

        # Domain validation and canonical HTTP -> HTTPS redirect.
        for label, req in (("public", public_request), ("local", local_request)):
            status, _, _ = req("/", host_header="evil.example")
            assert status == 421, f"{label}: unexpected domain was not rejected: {status}"
        status, hdrs, _ = request("http", redirect_port, "/hello?x=1", f"example.com:{redirect_port}")
        assert status == 308, f"HTTP redirect returned {status}"
        location = hdrs.get("location", [""])[0]
        assert location == f"https://example.com:{public_port}/hello?x=1", location
        log("Domain validation and HTTP -> HTTPS canonical redirect are OK")

        # Embedded reverse proxy on both listeners (prefix stripped by the route).
        for label, req in (("public", public_request), ("local", local_request)):
            status, hdrs, body = req("/proxy/")
            assert status == 200 and body == b"UPSTREAM_OK", (label, status, body[:200])
            assert hdrs.get("x-upstream-test", [""])[0] == "yes", (label, hdrs)
            status, _, body = req("/proxy/info.txt")
            assert status == 200 and body == b"UPSTREAM_INFO", (label, status, body[:200])
        log("Reverse proxy routing/prefix stripping is OK on both listeners")

        # Watcher updates the site without restarting Paper; both listeners serve it.
        (config_dir / "web" / "index.html").write_text(
            "<!doctype html><html><body><h1>STATIC_OK_WATCHER_OK</h1></body></html>\n",
            encoding="utf-8",
        )

        def watcher_updated_both() -> bool:
            s1, _, b1 = public_request("/")
            s2, _, b2 = local_request("/")
            return s1 == 200 and b"WATCHER_OK" in b1 and s2 == 200 and b"WATCHER_OK" in b2

        wait_for(15, "WebsiteWatcher to serve changed index.html on both listeners", watcher_updated_both)
        log("Website watcher live update is OK on both listeners")

        # Simultaneous requests to both listeners (static, PHP and reverse proxy).
        with ThreadPoolExecutor(max_workers=6) as pool:
            futures = [
                pool.submit(public_request, "/"),
                pool.submit(local_request, "/"),
                pool.submit(public_request, "/test.php"),
                pool.submit(local_request, "/test.php"),
                pool.submit(public_request, "/proxy/"),
                pool.submit(local_request, "/proxy/"),
            ]
            results = [future.result() for future in futures]
        assert results[0][0] == 200 and b"WATCHER_OK" in results[0][2], results[0][:2]
        assert results[1][0] == 200 and b"WATCHER_OK" in results[1][2], results[1][:2]
        assert results[2][0] == 200 and results[2][2].strip() == b"PHP_OK:GET:4", results[2][:2]
        assert results[3][0] == 200 and results[3][2].strip() == b"PHP_OK:GET:4", results[3][:2]
        assert results[4][0] == 200 and results[4][2] == b"UPSTREAM_OK", results[4][:2]
        assert results[5][0] == 200 and results[5][2] == b"UPSTREAM_OK", results[5][:2]
        log("Simultaneous local and public listener operation is OK")

        log("All HTTPS dual-listener checks passed; stopping Paper")
        stop_paper(process, pump_paper)

        def closed(port: int) -> bool:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
                sock.settimeout(1.0)
                return sock.connect_ex(("127.0.0.1", port)) != 0

        wait_for(
            15,
            "Paper shutdown to close both HTTPS listeners and the redirect port",
            lambda: closed(local_port) and closed(public_port) and closed(redirect_port),
        )
        web_log = config_dir / "logs" / "web.log"
        php_log = config_dir / "logs" / "php.log"
        if web_log.is_file():
            text = web_log.read_text(encoding="utf-8", errors="replace")
            assert "Embedded web server stopped" in text, "web.log missing shutdown line"
            assert f"https://127.0.0.1:{local_port}" in text, "web.log missing local listener address"
            assert f"https://0.0.0.0:{public_port}" in text, "web.log missing public listener address"
        else:
            raise AssertionError("logs/web.log was not created")
        if php_log.is_file():
            text = php_log.read_text(encoding="utf-8", errors="replace")
            assert "PHP runtime manager stopped" in text, "php.log missing PHP stop line"
        else:
            raise AssertionError("logs/php.log was not created")
        log("Graceful shutdown of both HTTPS listeners, watcher and PHP runtime is OK")

        # Phase 2: legacy web.yml (config-version 3, only web.host/web.port)
        # over plain HTTP must migrate to web.public.* and start the default
        # local listener on 127.0.0.1:8081.
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                probe.bind(("127.0.0.1", 8081))
            except OSError as exc:
                raise AssertionError(f"default local port 8081 is busy; cannot verify legacy defaults: {exc}")
        write_legacy_http_config(config_dir, http_public_port, php_cgi)
        process, lines, pump_paper, server_ready = launch_paper(WORK_DIR)
        wait_paper_ready(process, pump_paper, server_ready)

        migrated = (config_dir / "web.yml").read_text(encoding="utf-8")
        assert "config-version: 4" in migrated, "web.yml was not migrated to config-version 4"
        assert "local:" in migrated and "public:" in migrated, "migrated web.yml is missing listener sections"
        assert f"port: {http_public_port}" in migrated, "migrated web.yml lost the legacy public port"
        assert "\n  host:" not in migrated and "\n  port:" not in migrated, "legacy web.host/web.port keys were not removed"
        log("Legacy config-version 3 web.yml migrated to web.public.* with local defaults")

        http_local_host = "127.0.0.1:8081"
        http_public_host = f"example.com:{http_public_port}"

        def http_public_request(path: str, host_header: str = http_public_host, headers: dict[str, str] | None = None,
                                method: str = "GET", body: bytes | None = None):
            return request("http", http_public_port, path, host_header, method, headers, body)

        def http_local_request(path: str, host_header: str = http_local_host, headers: dict[str, str] | None = None,
                               method: str = "GET", body: bytes | None = None):
            return request("http", 8081, path, host_header, method, headers, body)

        def both_http_static() -> bool:
            s1, _, b1 = http_public_request("/")
            s2, _, b2 = http_local_request("/")
            return s1 == 200 and b"STATIC_OK" in b1 and s2 == 200 and b"STATIC_OK" in b2

        wait_for(60, "migrated default local HTTP listener and public HTTP listener", both_http_static)
        log("Local and public HTTP listeners are serving the same static site")

        status, hdrs, body = http_local_request("/")
        assert status == 200 and b"WATCHER_OK" in body, (status, body[:200])
        assert hdrs.get("content-type", [""])[0].startswith("text/html"), hdrs.get("content-type")
        status, _, _ = http_public_request("/", host_header="evil.example")
        assert status == 421, f"HTTP public listener did not reject an unexpected Host: {status}"

        def http_php_ready_both() -> bool:
            s1, _, b1 = http_public_request("/test.php")
            s2, _, b2 = http_local_request("/test.php")
            return (
                s1 == 200 and b1.strip() == b"PHP_OK:GET:4"
                and s2 == 200 and b2.strip() == b"PHP_OK:GET:4"
            )

        wait_for(45, "PHP GET on both HTTP listeners", http_php_ready_both)
        with ThreadPoolExecutor(max_workers=2) as pool:
            f1 = pool.submit(http_public_request, "/")
            f2 = pool.submit(http_local_request, "/")
            r1 = f1.result()
            r2 = f2.result()
        assert r1[0] == 200 and b"WATCHER_OK" in r1[2], r1[:2]
        assert r2[0] == 200 and b"WATCHER_OK" in r2[2], r2[:2]
        log("Simultaneous local and public HTTP listener operation is OK")

        log("All HTTP dual-listener checks passed; stopping Paper")
        stop_paper(process, pump_paper)
        wait_for(
            15,
            "Paper shutdown to close both HTTP listeners",
            lambda: closed(8081) and closed(http_public_port),
        )
        text = web_log.read_text(encoding="utf-8", errors="replace")
        assert "Embedded web server stopped" in text, "web.log missing second shutdown line"
        assert "http://127.0.0.1:8081" in text, "web.log missing HTTP local listener address"
        assert f"http://0.0.0.0:{http_public_port}" in text, "web.log missing HTTP public listener address"
        text = php_log.read_text(encoding="utf-8", errors="replace")
        assert "PHP runtime manager stopped" in text, "php.log missing second PHP stop line"
        log("Graceful shutdown of both HTTP listeners, watcher and PHP runtime is OK")
        log("Legacy web.yml compatibility and HTTP dual-listener checks are OK")
        return 0
    except Exception as exc:
        failure = f"{type(exc).__name__}: {exc}"
        return 1
    finally:
        try:
            if process is not None and process.poll() is None:
                if process.stdin is not None:
                    try:
                        process.stdin.write("stop\n")
                        process.stdin.flush()
                    except Exception:
                        pass
                try:
                    process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=10)
        except Exception:
            pass
        try:
            upstream_server.shutdown()
            upstream_server.server_close()
        except Exception:
            pass
        if failure is not None:
            print(f"ERROR: {failure}", file=sys.stderr)
            print("===== Last Paper output =====", file=sys.stderr)
            for line in lines[-80:]:
                print(line, file=sys.stderr)
            for relative in ("logs/web.log", "logs/php.log", "logs/errors.log", "logs/security.log"):
                path = WORK_DIR / "plugins" / "CobblemonPaper" / relative
                if path.is_file():
                    print(f"===== {relative} ===== ", file=sys.stderr)
                    print(path.read_text(encoding="utf-8", errors="replace")[-6000:], file=sys.stderr)
        # Keep logs only on failure for diagnosis; /tmp is not an artifact upload.
        if failure is None and WORK_DIR.exists():
            shutil.rmtree(WORK_DIR, ignore_errors=True)


def main() -> int:
    try:
        return run()
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
