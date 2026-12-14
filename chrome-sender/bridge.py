#!/usr/bin/env python3
"""
OpenMirror Local Bridge for Chrome Extension (MV3) -> Roku TV.
Zero external pip dependencies (uses Python stdlib + ffmpeg).
- WebSocket server on 127.0.0.1:8766 (receives WebM chunks from Chrome offscreen MediaRecorder)
- HTTP control + HLS server on 0.0.0.0:8765 (serves /stream.m3u8 & .ts segments to Roku)
"""
import base64
import functools
import hashlib
import http.server
import json
import pathlib
import shutil
import socket
import struct
import subprocess
import threading
import time
import urllib.parse
import urllib.request

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
HLS_DIR = pathlib.Path("/tmp/openmirror-chrome-hls")
HTTP_PORT = 8765
WS_PORT = 8766


def get_lan_ip(target_ip="192.168.15.8"):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((target_ip, 8060))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


def discover_roku(timeout=2.0):
    msg = (
        "M-SEARCH * HTTP/1.1\r\n"
        "HOST: 239.255.255.250:1900\r\n"
        'MAN: "ssdp:discover"\r\n'
        "ST: roku:ecp\r\n\r\n"
    )
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.settimeout(timeout)
    found = []
    seen = set()
    try:
        sock.sendto(msg.encode(), ("239.255.255.250", 1900))
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                data, addr = sock.recvfrom(4096)
                ip = addr[0]
                if ip not in seen and b"roku:ecp" in data.lower():
                    seen.add(ip)
                    found.append(fetch_roku_info(ip))
            except socket.timeout:
                break
    finally:
        sock.close()
    return found


def fetch_roku_info(ip):
    name, model = f"Roku ({ip})", "Roku"
    try:
        with urllib.request.urlopen(f"http://{ip}:8060/query/device-info", timeout=1.5) as r:
            xml = r.read().decode(errors="ignore")
            for tag in ("friendly-device-name", "user-device-name"):
                if f"<{tag}>" in xml:
                    name = xml.split(f"<{tag}>", 1)[1].split(f"</{tag}>", 1)[0].strip()
                    break
            for tag in ("friendly-model-name", "model-name"):
                if f"<{tag}>" in xml:
                    model = xml.split(f"<{tag}>", 1)[1].split(f"</{tag}>", 1)[0].strip()
                    break
    except Exception:
        pass
    return {"ip": ip, "name": name, "model": model}


def launch_roku(roku_ip, stream_url):
    encoded = urllib.parse.quote(stream_url, safe="")
    for endpoint in (f"/launch/dev?streamUrl={encoded}", f"/input?streamUrl={encoded}"):
        try:
            req = urllib.request.Request(f"http://{roku_ip}:8060{endpoint}", method="POST")
            with urllib.request.urlopen(req, timeout=2.5) as r:
                if 200 <= r.status < 300:
                    return True
        except Exception:
            pass
    return False


def stop_roku(roku_ip):
    try:
        req = urllib.request.Request(f"http://{roku_ip}:8060/input?action=stop", method="POST")
        urllib.request.urlopen(req, timeout=2.0).close()
    except Exception:
        pass


class BridgeState:
    def __init__(self):
        self.lock = threading.Lock()
        self.ffmpeg = None
        self.roku_ip = None
        self.launched = False

    def start_stream(self, roku_ip):
        with self.lock:
            self.stop_stream_locked()
            shutil.rmtree(HLS_DIR, ignore_errors=True)
            HLS_DIR.mkdir(parents=True, exist_ok=True)
            self.roku_ip = roku_ip
            self.launched = False
            self.ffmpeg = subprocess.Popen(
                [
                    "ffmpeg", "-y",
                    "-fflags", "nobuffer",
                    "-flags", "low_delay",
                    "-i", "pipe:0",
                    "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                    "-profile:v", "baseline", "-level", "3.1", "-pix_fmt", "yuv420p",
                    "-g", "15", "-keyint_min", "15", "-sc_threshold", "0",
                    "-b:v", "3000k",
                    "-c:a", "aac", "-b:a", "128k", "-ar", "48000",
                    "-f", "hls",
                    "-hls_time", "1",
                    "-hls_list_size", "4",
                    "-hls_flags", "delete_segments+independent_segments",
                    str(HLS_DIR / "stream.m3u8"),
                ],
                stdin=subprocess.PIPE,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )

    def write_chunk(self, data):
        with self.lock:
            proc = self.ffmpeg
            if proc and proc.stdin:
                try:
                    proc.stdin.write(data)
                    proc.stdin.flush()
                except BrokenPipeError:
                    pass
                if not self.launched and self.roku_ip:
                    m3u8 = HLS_DIR / "stream.m3u8"
                    if m3u8.exists() and "TARGETDURATION" in m3u8.read_text(errors="ignore"):
                        self.launched = True
                        lan_ip = get_lan_ip(self.roku_ip)
                        url = f"http://{lan_ip}:{HTTP_PORT}/stream.m3u8"
                        threading.Thread(target=launch_roku, args=(self.roku_ip, url), daemon=True).start()

    def stop_stream(self):
        with self.lock:
            self.stop_stream_locked()

    def stop_stream_locked(self):
        if self.roku_ip and self.launched:
            threading.Thread(target=stop_roku, args=(self.roku_ip,), daemon=True).start()
        if self.ffmpeg:
            try:
                if self.ffmpeg.stdin:
                    self.ffmpeg.stdin.close()
                self.ffmpeg.terminate()
                self.ffmpeg.wait(timeout=2)
            except Exception:
                pass
            self.ffmpeg = None
        self.launched = False


STATE = BridgeState()


class ControlAndHlsHandler(http.server.SimpleHTTPRequestHandler):
    def end_headers(self):
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Cache-Control", "no-cache, no-store")
        super().end_headers()

    def do_GET(self):
        if self.path == "/discover":
            devices = discover_roku()
            body = json.dumps({"devices": devices}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        super().do_GET()

    def log_message(self, fmt, *args):
        pass


def recv_exact(conn, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def handle_ws_client(conn):
    try:
        raw = b""
        while b"\r\n\r\n" not in raw:
            part = conn.recv(4096)
            if not part:
                return
            raw += part
        headers = raw.decode(errors="ignore")
        key = ""
        query_ip = ""
        first_line = headers.splitlines()[0]
        if "?" in first_line:
            qs = urllib.parse.parse_qs(first_line.split(" ")[1].split("?", 1)[1])
            query_ip = qs.get("rokuIp", [""])[0]
        for line in headers.splitlines():
            if line.lower().startswith("sec-websocket-key:"):
                key = line.split(":", 1)[1].strip()
                break
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
        conn.sendall(
            (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
            ).encode()
        )
        if not query_ip:
            devs = discover_roku(1.5)
            query_ip = devs[0]["ip"] if devs else ""
        if not query_ip:
            return
        print(f"[OpenMirror Bridge] Streaming to Roku {query_ip}")
        STATE.start_stream(query_ip)

        while True:
            hdr = recv_exact(conn, 2)
            if not hdr:
                break
            b1, b2 = hdr[0], hdr[1]
            opcode = b1 & 0x0F
            if opcode == 0x8:  # close
                break
            masked = (b2 & 0x80) != 0
            length = b2 & 0x7F
            if length == 126:
                ext = recv_exact(conn, 2)
                if not ext:
                    break
                length = struct.unpack("!H", ext)[0]
            elif length == 127:
                ext = recv_exact(conn, 8)
                if not ext:
                    break
                length = struct.unpack("!Q", ext)[0]
            mask = recv_exact(conn, 4) if masked else b"\x00\x00\x00\x00"
            payload = recv_exact(conn, length) if length > 0 else b""
            if payload is None:
                break
            if masked:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            if opcode == 0x2 and payload:  # binary WebM chunk
                STATE.write_chunk(payload)
    finally:
        STATE.stop_stream()
        conn.close()
        print("[OpenMirror Bridge] Stream stopped")


def run_ws_server():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", WS_PORT))
    srv.listen(4)
    print(f"[OpenMirror Bridge] WebSocket listening on ws://127.0.0.1:{WS_PORT}")
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=handle_ws_client, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    HLS_DIR.mkdir(parents=True, exist_ok=True)
    threading.Thread(target=run_ws_server, daemon=True).start()
    handler = functools.partial(ControlAndHlsHandler, directory=str(HLS_DIR))
    httpd = http.server.ThreadingHTTPServer(("0.0.0.0", HTTP_PORT), handler)
    print(f"[OpenMirror Bridge] HTTP/HLS listening on http://0.0.0.0:{HTTP_PORT}")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        STATE.stop_stream()
