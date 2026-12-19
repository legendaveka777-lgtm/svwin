#!/usr/bin/env python3
"""SvWin vs Xray head-to-head stand on real servers (T328).

Per server and per client (SvWin release build, Xray-core) the stand measures
through a local SOCKS5 listener:

  short   200 sequential short HTTP requests: socks accept, setup
          (CONNECT -> SOCKS reply), TTFB (GET -> first byte), total
          (connect to local SOCKS -> first byte), ok/error classification
  mib     5 x 1 MiB downloads to a fixed fast HTTP target: median + IQR,
          Mbit/s, body bytes, per-transfer time
  steady  60 s with N downloading threads: p50/p95/p99 TTFB, Mbit/s, errors
          and drops
  cpu     utime+stime from /proc/<pid>/stat during throughput phases divided
          by transferred bytes -> us/MiB (down + up recorded separately)
  rss     VmRSS and VmHWM after warmup, MiB

Every run records loadavg and /proc/pressure/io before, after and (once per
second) during the measurement.  A variant whose sampled io.pressure some
avg10 exceeds 20 is marked UNRELIABLE and retried.

Secrets are read only from dist/priv/ and never printed: profiles are named by
key ("saved:0", "sub7:0") and transport type.  Temporary client configs and
logs live in a private work directory and are removed afterwards.
"""
import argparse
import atexit
import base64
import copy
import json
import os
import re
import shutil
import signal
import socket
import ssl
import statistics
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parent))
try:
    from _paths import binary  # noqa: E402
except ImportError:  # the public mirror ships head2head.py without _paths.py
    def binary(name, profile="release"):
        return ROOT / "target" / profile / name

PRIV = ROOT / "dist" / "priv"
HZ = os.sysconf(os.sysconf_names["SC_CLK_TCK"])
PRESSURE_LIMIT = 20.0

# Non-secret human labels for the default servers.  Unknown keys fall back to
# the key plus the transport description parsed from the outbound.
LABELS = {
    "saved:0": "DE · TCP+REALITY+Vision",
    "saved:2": "NL · TCP+REALITY+Vision",
    "saved:7": "FR · TCP+REALITY+Vision",
    "saved:11": "SE · TCP+REALITY+Vision",
    "saved:24": "US · TCP+REALITY+Vision",
    "saved:20": "RU-1 · TCP+REALITY+Vision",
    "sub7:0": "sub7 #0 · gRPC+REALITY",
}
DEFAULT_PROFILES = "saved:0,saved:2,saved:11,saved:24,sub7:0"


# ------------------------------------------------------------------ helpers ---

def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def read_pressure():
    out = {}
    try:
        text = Path("/proc/pressure/io").read_text()
    except OSError:
        return {"some10": float("nan"), "some60": float("nan"),
                "full10": float("nan"), "total_us": 0}
    for line in text.splitlines():
        parts = line.split()
        kind = parts[0]
        vals = {}
        for p in parts[1:]:
            if "=" in p:
                k, v = p.split("=", 1)
                try:
                    vals[k] = float(v)
                except ValueError:
                    pass
        if kind == "some":
            out.update(some10=vals.get("avg10", float("nan")),
                       some60=vals.get("avg60", float("nan")))
        elif kind == "full":
            out.update(full10=vals.get("avg10", float("nan")))
        if "total" in vals:
            out["total_us"] = vals["total"]
    return out


def read_loadavg():
    try:
        return [float(x) for x in Path("/proc/loadavg").read_text().split()[:3]]
    except OSError:
        return [float("nan")] * 3


def wait_pressure(limit, timeout):
    """Waits (bounded) until io.pressure some avg10 is at most `limit`."""
    end = time.time() + max(0.0, timeout)
    while True:
        p = read_pressure().get("some10", float("nan"))
        if p == p and p <= limit:
            return p
        if time.time() >= end:
            return p
        time.sleep(5)


def detect_bypass_mark():
    """Firewall mark of the first `fwmark ... lookup main` rule (like SvWin)."""
    try:
        res = subprocess.run(["ip", "rule", "show"], capture_output=True, text=True, timeout=5)
        for line in res.stdout.splitlines():
            if "lookup main" in line:
                m = re.search(r"fwmark\s+(0x[0-9a-fA-F]+|[0-9a-fA-F]+)", line)
                if m:
                    tok = m.group(1)
                    return int(tok, 16) if tok.startswith("0x") else int(tok, 10)
    except Exception:
        pass
    return 1


def pct(values, q):
    vals = sorted(v for v in values if v is not None)
    if not vals:
        return None
    if q == 50:
        return statistics.median(vals)
    # nearest-rank on the upper side (matches ttfb_region.py style)
    idx = min(len(vals) - 1, int(round(q / 100.0 * (len(vals) - 1))))
    return vals[idx]


def median_iqr(values):
    vals = sorted(values)
    if not vals:
        return {"n": 0, "median": None, "q25": None, "q75": None, "iqr": None}
    n = len(vals)
    med = statistics.median(vals)
    if n == 1:
        return {"n": n, "median": med, "q25": med, "q75": med, "iqr": 0.0}
    # linear-interpolated quartiles
    def quant(p):
        k = (n - 1) * p
        lo = int(k)
        hi = min(n - 1, lo + 1)
        return vals[lo] + (vals[hi] - vals[lo]) * (k - lo)
    q25, q75 = quant(0.25), quant(0.75)
    return {"n": n, "median": med, "q25": q25, "q75": q75, "iqr": q75 - q25}


def stats_block(values):
    return {
        "n": len(values),
        "p50": pct(values, 50),
        "p95": pct(values, 95),
        "p99": pct(values, 99),
        "min": min(values) if values else None,
        "max": max(values) if values else None,
    }


# ---------------------------------------------------------------- profiles ---

def parse_vless(link, tag="proxy"):
    u = urllib.parse.urlparse(link.strip())
    q = urllib.parse.parse_qs(u.query)
    g = lambda k, d="": q.get(k, [d])[0]
    net = g("type", "tcp")
    sec = g("security", "none")
    user = {"id": urllib.parse.unquote(u.username or ""),
            "encryption": g("encryption", "none")}
    flow = g("flow")
    if flow:
        user["flow"] = flow
    out = {
        "tag": tag,
        "protocol": "vless",
        "settings": {"vnext": [{"address": u.hostname, "port": int(u.port),
                                "users": [user]}]},
        "streamSettings": {"network": net, "security": sec},
    }
    ss = out["streamSettings"]
    if sec == "reality":
        rs = {"serverName": g("sni") or u.hostname,
              "fingerprint": g("fp") or "chrome",
              "publicKey": g("pbk"),
              "shortId": g("sid"),
              "spiderX": g("spx")}
        ss["realitySettings"] = rs
    elif sec == "tls":
        ts = {}
        if g("sni"):
            ts["serverName"] = g("sni")
        if g("fp"):
            ts["fingerprint"] = g("fp")
        if g("alpn"):
            ts["alpn"] = g("alpn").split(",")
        ss["tlsSettings"] = ts
    if net == "tcp":
        ss["tcpSettings"] = {"header": {"type": g("headerType", "none")}}
    elif net == "grpc":
        gs = {"serviceName": g("serviceName")}
        if g("mode"):
            gs["multiMode"] = g("mode") == "multi"
        ss["grpcSettings"] = gs
    elif net == "ws":
        ss["wsSettings"] = {"path": g("path", "/")}
    return out


def decode_subscription_blob(raw):
    text = raw.strip()
    if "vless://" in text or "://" in text:
        return text
    try:
        pad = text + "=" * (-len(text) % 4)
        data = base64.b64decode(pad.replace("-", "+").replace("_", "/"))
        return data.decode("utf-8", "replace")
    except Exception:
        return text


def fetch_url_marked(url, mark, timeout=35):
    """Minimal HTTP(S) GET with SO_MARK; never logs the URL."""
    u = urllib.parse.urlparse(url)
    host = u.hostname
    port = u.port or (443 if u.scheme == "https" else 80)
    path = u.path or "/"
    if u.query:
        path += "?" + u.query
    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    last = None
    for fam, typ, proto, _, sa in infos:
        try:
            s = socket.socket(fam, typ, proto)
            s.settimeout(timeout)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_MARK, mark)
            s.connect(sa)
            if u.scheme == "https":
                ctx = ssl.create_default_context()
                s = ctx.wrap_socket(s, server_hostname=host)
            req = (f"GET {path} HTTP/1.1\r\nHost: {host}\r\n"
                   "User-Agent: v2rayN/6.0\r\nConnection: close\r\n\r\n")
            s.sendall(req.encode())
            data = b""
            while len(data) < 4_000_000:
                chunk = s.recv(65536)
                if not chunk:
                    break
                data += chunk
            s.close()
            head, _, body = data.partition(b"\r\n\r\n")
            first = head.split(b"\r\n", 1)[0]
            if b" 200 " not in first:
                raise RuntimeError(f"subscription http status {first[:40]!r}")
            return body
        except Exception as err:
            last = err
    raise RuntimeError(f"subscription fetch failed: {type(last).__name__}") from None


def load_profiles(mark):
    profiles = {}
    cache = PRIV / "subscription-cache.json"
    if cache.exists():
        doc = json.loads(cache.read_text())
        text = decode_subscription_blob(doc.get("body", ""))
        idx = 0
        for line in text.splitlines():
            line = line.strip()
            if not line.startswith("vless://"):
                continue
            profiles[f"saved:{idx}"] = parse_vless(line)
            idx += 1
    sub7_file = PRIV / "sub7-playlist.json"
    if not sub7_file.exists():
        raw_file = PRIV / "sub7.txt"
        url = os.environ.get("SUB7_URL")
        if not url and (PRIV / "sub7.url").exists():
            url = (PRIV / "sub7.url").read_text().strip()
        if not raw_file.exists() and url:
            try:
                raw_file.write_bytes(fetch_url_marked(url, mark))
                os.chmod(raw_file, 0o600)
            except Exception as err:
                log(f"sub7 fetch unavailable ({type(err).__name__}); continuing without sub7")
        if raw_file.exists():
            text = decode_subscription_blob(raw_file.read_text(errors="replace"))
            outs = [{"outbounds": [parse_vless(l)]}
                    for l in text.splitlines() if l.strip().startswith("vless://")]
            sub7_file.write_text(json.dumps(outs))
            os.chmod(sub7_file, 0o600)
    if sub7_file.exists():
        entries = json.loads(sub7_file.read_text())
        idx = 0
        for entry in entries:
            outs = entry.get("outbounds", []) if isinstance(entry, dict) else []
            for out in outs:
                if out.get("protocol") != "vless":
                    continue
                out = copy.deepcopy(out)
                out["tag"] = "proxy"
                profiles[f"sub7:{idx}"] = out
                idx += 1
    return profiles


def profile_type(out):
    ss = out.get("streamSettings") or {}
    parts = [str(ss.get("network") or "tcp"), str(ss.get("security") or "none")]
    try:
        user = out["settings"]["vnext"][0]["users"][0]
        flow = user.get("flow") or ""
        if "vision" in flow:
            parts.append("Vision")
        enc = user.get("encryption") or "none"
        if enc not in ("", "none"):
            parts.append("mlkem")
    except Exception:
        pass
    return "+".join(parts)


def profile_label(key, out):
    if key in LABELS:
        return LABELS[key]
    return f"{key} · {profile_type(out)}"


# ----------------------------------------------------------------- process ---

_active = set()


def kill_proc(proc):
    if proc is None:
        return
    try:
        if proc.poll() is None:
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    pass
    finally:
        _active.discard(proc)


def cleanup_all():
    for p in list(_active):
        kill_proc(p)


atexit.register(cleanup_all)


def _on_signal(signum, frame):
    raise KeyboardInterrupt(f"signal {signum}")


signal.signal(signal.SIGTERM, _on_signal)
signal.signal(signal.SIGINT, _on_signal)


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def wait_port(port, proc, seconds=20):
    end = time.time() + seconds
    while time.time() < end:
        if proc.poll() is not None:
            return False
        try:
            socket.create_connection(("127.0.0.1", port), 0.4).close()
            return True
        except OSError:
            time.sleep(0.05)
    return False


def port_closed(port):
    try:
        s = socket.create_connection(("127.0.0.1", port), 0.3)
        s.close()
        return False
    except OSError:
        return True


def read_cpu_ticks(pid):
    try:
        data = Path(f"/proc/{pid}/stat").read_text()
        parts = data.rsplit(")", 1)[1].split()
        return int(parts[11]) + int(parts[12])
    except (OSError, IndexError, ValueError):
        return None


def read_mem(pid):
    out = {"rss_mib": None, "hwm_mib": None}
    try:
        for line in Path(f"/proc/{pid}/status").read_text().splitlines():
            if line.startswith("VmRSS:"):
                out["rss_mib"] = int(line.split()[1]) / 1024.0
            elif line.startswith("VmHWM:"):
                out["hwm_mib"] = int(line.split()[1]) / 1024.0
    except (OSError, ValueError):
        pass
    return out


# ------------------------------------------------------------------- socks ---

class ProbeError(Exception):
    def __init__(self, status):
        super().__init__(status)
        self.status = status


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ProbeError("reset")
        buf += chunk
    return buf


def socks_connect(port, ip, target_port, timeout):
    t0 = time.perf_counter()
    try:
        s = socket.create_connection(("127.0.0.1", port), timeout)
    except (socket.timeout, TimeoutError):
        raise ProbeError("socks-timeout")
    except ConnectionRefusedError:
        raise ProbeError("socks-refused")
    except OSError as err:
        raise ProbeError(f"socks-os-{err.errno}")
    s.settimeout(timeout)
    try:
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        t1 = time.perf_counter()
        s.sendall(b"\x05\x01\x00")
        greet = recv_exact(s, 2)
        if greet != b"\x05\x00":
            raise ProbeError("socks-greet")
        t2 = time.perf_counter()
        s.sendall(b"\x05\x01\x00\x01" + socket.inet_aton(ip) + struct.pack(">H", target_port))
        reply = recv_exact(s, 4)
        if reply[1] != 0:
            code = reply[1]
            if code == 1:
                raise ProbeError("socks-0x01")
            raise ProbeError(f"socks-{code:#04x}")
        atyp = reply[3]
        skip = {1: 4, 4: 16}.get(atyp)
        if atyp == 3:
            skip = recv_exact(s, 1)[0]
        if skip is None:
            raise ProbeError("socks-bad-atyp")
        recv_exact(s, skip + 2)
        t3 = time.perf_counter()
    except (socket.timeout, TimeoutError):
        try:
            s.close()
        except OSError:
            pass
        raise ProbeError("socks-timeout")
    except (ConnectionResetError, BrokenPipeError):
        try:
            s.close()
        except OSError:
            pass
        raise ProbeError("socks-reset")
    except ProbeError:
        try:
            s.close()
        except OSError:
            pass
        raise
    except OSError as err:
        try:
            s.close()
        except OSError:
            pass
        raise ProbeError(f"socks-os-{err.errno}")
    return s, (t1 - t0) * 1e3, (t2 - t1) * 1e3, (t3 - t2) * 1e3


def proxy_http(port, ip, hostname, target_port, path, timeout,
               expect_ok=True, max_body=8 * 1024 * 1024):
    """One SOCKS CONNECT + HTTP/1.1 GET.  Returns a row without body bytes."""
    row = {"status": "error", "bytes_sent": 0, "recv_bytes": 0, "body_bytes": 0}
    started = time.perf_counter()
    sock = None
    try:
        sock, accept_ms, greet_ms, setup_ms = socks_connect(port, ip, target_port, timeout)
        row.update(socks_accept_ms=accept_ms, socks_greet_ms=greet_ms,
                   setup_ms=setup_ms)
        t_send = time.perf_counter()
        req = (f"GET {path} HTTP/1.1\r\nHost: {hostname}\r\n"
               "User-Agent: head2head/1\r\nAccept: */*\r\n"
               "Connection: close\r\n\r\n").encode()
        row["bytes_sent"] = len(req)
        sock.sendall(req)
        first = None
        buf = bytearray()
        header_done = False
        clen = None
        code = None
        status = "ok"
        body_bytes = 0
        recv_total = 0
        t_done = None
        while True:
            try:
                chunk = sock.recv(65536)
            except (socket.timeout, TimeoutError):
                status = "timeout"
                break
            except (ConnectionResetError, BrokenPipeError):
                status = "reset"
                break
            if not chunk:
                if first is None:
                    status = "empty"
                elif not header_done:
                    status = "bad-response"
                elif clen is not None and body_bytes < clen:
                    status = "dropped"
                else:
                    status = "ok"
                t_done = time.perf_counter()
                break
            if first is None:
                first = time.perf_counter()
                row["ttfb_ms"] = (first - t_send) * 1e3
                row["total_ms"] = (first - started) * 1e3
            recv_total += len(chunk)
            if not header_done:
                buf.extend(chunk)
                idx = buf.find(b"\r\n\r\n")
                if idx < 0:
                    if len(buf) > 65536:
                        status = "bad-response"
                        break
                    continue
                head = bytes(buf[:idx]).decode("latin-1", "replace")
                body_bytes += len(buf) - (idx + 4)
                buf.clear()
                header_done = True
                first_line = head.split("\r\n", 1)[0].split()
                code = int(first_line[1]) if len(first_line) > 1 and first_line[1].isdigit() else 0
                row["http_status"] = code
                m = re.search(r"(?im)^content-length:\s*(\d+)", head)
                if m:
                    clen = int(m.group(1))
                    row["content_length"] = clen
                if expect_ok and not (200 <= code < 400):
                    status = f"http-{code}"
                    t_done = time.perf_counter()
                    break
                if clen is not None and body_bytes >= clen:
                    status = "ok"
                    t_done = time.perf_counter()
                    break
            else:
                body_bytes += len(chunk)
                if clen is not None and body_bytes >= clen:
                    status = "ok"
                    t_done = time.perf_counter()
                    break
                if body_bytes > max_body:
                    status = "too-large"
                    t_done = time.perf_counter()
                    break
        if t_done is None:
            t_done = time.perf_counter()
        row["recv_bytes"] = recv_total
        row["body_bytes"] = body_bytes
        row["request_ms"] = (t_done - t_send) * 1e3
        row["duration_ms"] = (t_done - started) * 1e3
        row["status"] = status
        if status != "ok" and first is not None and "ttfb_ms" not in row:
            row["ttfb_ms"] = (first - t_send) * 1e3
        return row
    except ProbeError as err:
        row["status"] = err.status
        return row
    except (socket.timeout, TimeoutError):
        row["status"] = "timeout"
        return row
    except (ConnectionResetError, BrokenPipeError):
        row["status"] = "reset"
        return row
    except OSError as err:
        row["status"] = f"os-{err.errno or 'err'}"
        return row
    finally:
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass


def classify(status):
    s = str(status)
    if s == "ok":
        return "ok"
    if "timeout" in s:
        return "timeout"
    if "reset" in s:
        return "reset"
    if s == "socks-0x01":
        return "0x01"
    if s == "dropped":
        return "drop"
    if s == "empty":
        return "empty"
    if s.startswith("http-"):
        return s
    return s


def error_summary(rows):
    counts = Counter(r.get("status") for r in rows)
    cls = Counter(classify(r.get("status")) for r in rows)
    n = len(rows)
    ok = sum(1 for r in rows if r.get("status") == "ok")
    return {
        "requests": n,
        "ok": ok,
        "error_fraction": (n - ok) / n if n else None,
        "statuses": dict(counts),
        "classes": dict(cls),
    }


# ------------------------------------------------------------------ runner ---

class PressureMonitor:
    def __init__(self):
        self.samples = []
        self.max_some10 = float("-inf")
        self._stop = threading.Event()
        self._thread = None

    def start(self):
        self._stop.clear()
        self._sample()
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def _sample(self):
        p = read_pressure()
        self.samples.append({"t": time.time(), "some10": p.get("some10"),
                             "full10": p.get("full10")})
        v = p.get("some10")
        if v is not None and v == v:
            self.max_some10 = max(self.max_some10, v)

    def _run(self):
        while not self._stop.wait(1.0):
            self._sample()

    def stop(self):
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2)
        self._sample()
        return self.max_some10


def make_client_config(profile_out, port, mark, for_xray):
    out = copy.deepcopy(profile_out)
    out["tag"] = "proxy"
    if for_xray:
        ss = out.setdefault("streamSettings", {})
        ss.setdefault("sockopt", {})["mark"] = mark
    return {
        "log": {"loglevel": "warning"},
        "inbounds": [{"listen": "127.0.0.1", "port": port, "protocol": "socks",
                      "settings": {"auth": "noauth", "udp": False}}],
        "outbounds": [out, {"tag": "direct", "protocol": "freedom"}],
    }


def prepare_settings(workdir, mark):
    src = PRIV / "settings.json"
    if not src.exists():
        raise SystemExit(f"missing private settings copy: {src}")
    st = json.loads(src.read_text())
    # SvWin reads the tunnel mark from `ip rule` itself; the settings value is
    # only the fallback, so keep it equal to the detected bypass mark ().
    st["mark"] = mark
    st["tun"] = False
    sub = st.get("subscription")
    if isinstance(sub, dict):
        sub["url"] = ""
        sub["user_agents"] = {}
    elif isinstance(sub, str):
        st["subscription"] = ""
    dst = workdir / "settings.json"
    dst.write_text(json.dumps(st))
    os.chmod(dst, 0o600)
    return dst


def launch_client(variant, out, port, args, workdir, settings_path, mark):
    cfg = make_client_config(out, port, mark, for_xray=(variant == "xray"))
    cfg_path = workdir / f"client-{variant}-{port}.json"
    cfg_path.write_text(json.dumps(cfg))
    os.chmod(cfg_path, 0o600)
    log_path = workdir / f"client-{variant}-{port}.log"
    logf = open(log_path, "wb")
    if variant == "xray":
        argv = [args.xray, "run", "-c", str(cfg_path)]
    else:
        argv = [args.desktop, "run", "--config", str(cfg_path),
                "--socks", f"127.0.0.1:{port}", "--hwid", "1",
                "--settings", str(settings_path), "--no-health",
                "--no-sub-refresh", "--log-level", "warn"]
        argv.extend(args.svwin_arg)
    proc = subprocess.Popen(argv, stdout=logf, stderr=logf,
                            stdin=subprocess.DEVNULL, start_new_session=True)
    _active.add(proc)
    return proc, logf, cfg_path, log_path


def stop_client(proc, logf, cfg_path, log_path, port):
    kill_proc(proc)
    try:
        logf.close()
    except Exception:
        pass
    for p in (cfg_path, log_path):
        try:
            Path(p).unlink(missing_ok=True)
        except OSError:
            pass
    closed = port_closed(port)
    return closed


def short_phase(port, ip, host, target_port, path, timeout, count):
    rows = []
    for _ in range(count):
        rows.append(proxy_http(port, ip, host, target_port, path, timeout))
    return rows


def mib_phase(port, ip, host, target_port, path, timeout, runs):
    rows = []
    for _ in range(runs):
        rows.append(proxy_http(port, ip, host, target_port, path, timeout,
                               max_body=4 * 1024 * 1024))
    return rows


def steady_phase(port, ip, host, target_port, path, timeout, duration, threads):
    stop_at = time.monotonic() + duration
    results = [[] for _ in range(threads)]

    def worker(idx):
        local = results[idx]
        while time.monotonic() < stop_at:
            local.append(proxy_http(port, ip, host, target_port, path, timeout,
                                    max_body=4 * 1024 * 1024))

    t0 = time.monotonic()
    workers = [threading.Thread(target=worker, args=(i,), daemon=True)
               for i in range(threads)]
    for w in workers:
        w.start()
    for w in workers:
        w.join()
    elapsed = time.monotonic() - t0
    rows = [r for local in results for r in local]
    # keep deterministic order: by request start is not recorded; sort by ttfb None last
    return rows, elapsed


def run_variant(variant, out, args, workdir, settings_path, mark, ip, host,
                target_port, path, mib_ip, mib_host, mib_port, mib_path):
    res = {"variant": variant, "attempts": []}
    for attempt in range(1, args.retries + 2):
        waiting_since = time.time()
        p_now = wait_pressure(PRESSURE_LIMIT, args.pressure_wait)
        waited = time.time() - waiting_since
        if waited >= 1:
            log(f"  {variant}: waited {waited:.0f}s for io.pressure, now {fmt(p_now,1)}%")
        port = free_port()
        proc = logf = cfg_path = log_path = None
        mon = PressureMonitor()
        pressure_before = read_pressure()
        load_before = read_loadavg()
        started = time.time()
        try:
            proc, logf, cfg_path, log_path = launch_client(
                variant, out, port, args, workdir, settings_path, mark)
            if not wait_port(port, proc, 20):
                attempts = res["attempts"]
                attempts.append({"attempt": attempt, "start_error": "client did not open SOCKS port"})
                log(f"  {variant}: client did not open port (attempt {attempt})")
                continue
            mon.start()
            # ---------------- warmup ----------------
            warm_rows = []
            for _ in range(3):
                warm_rows.append(proxy_http(port, ip, host, target_port, path,
                                            args.request_timeout))
            if args.mib_runs > 0 or args.steady > 0:
                warm_rows.append(proxy_http(port, mib_ip, mib_host, mib_port, mib_path,
                                            args.download_timeout,
                                            max_body=4 * 1024 * 1024))
            mem_warm = read_mem(proc.pid)
            cpu0 = read_cpu_ticks(proc.pid)

            # ---------------- short ----------------
            row0 = {"t": time.time(), "phase": "short_start"}
            short_rows = short_phase(port, ip, host, target_port, path,
                                     args.request_timeout, args.short)
            cpu1 = read_cpu_ticks(proc.pid)
            short_cpu = (cpu1 - cpu0) / HZ if cpu0 is not None and cpu1 is not None else 0.0
            short_ok = [r for r in short_rows if r.get("status") == "ok"]

            # ---------------- 1 MiB ----------------
            mib_rows = []
            mib_cpu = 0.0
            if args.mib_runs > 0:
                c0 = read_cpu_ticks(proc.pid)
                mib_rows = mib_phase(port, mib_ip, mib_host, mib_port, mib_path,
                                     args.download_timeout, args.mib_runs)
                c1 = read_cpu_ticks(proc.pid)
                if c0 is not None and c1 is not None:
                    mib_cpu = (c1 - c0) / HZ

            # ---------------- steady 60 s ----------------
            steady_rows = []
            steady_elapsed = 0.0
            steady_cpu = 0.0
            if args.steady > 0:
                c0 = read_cpu_ticks(proc.pid)
                steady_rows, steady_elapsed = steady_phase(
                    port, mib_ip, mib_host, mib_port, mib_path,
                    args.download_timeout, args.steady, args.steady_threads)
                c1 = read_cpu_ticks(proc.pid)
                if c0 is not None and c1 is not None:
                    steady_cpu = (c1 - c0) / HZ

            mem_end = read_mem(proc.pid)
            cpu_end = read_cpu_ticks(proc.pid)
            max_pressure = mon.stop()
            pressure_after = read_pressure()
            load_after = read_loadavg()
            finished = time.time()
            reliable = (max_pressure <= PRESSURE_LIMIT
                        and pressure_before.get("some10", 0) <= PRESSURE_LIMIT
                        and pressure_after.get("some10", 0) <= PRESSURE_LIMIT)
            attempt_res = {
                "attempt": attempt,
                "port": port,
                "reliable": reliable,
                "pressure_before": pressure_before,
                "pressure_after": pressure_after,
                "pressure_max_some10": max_pressure,
                "load_before": load_before,
                "load_after": load_after,
                "started": started,
                "finished": finished,
                "warmup_statuses": dict(Counter(r["status"] for r in warm_rows)),
            }
            # short stats
            setups = [r["setup_ms"] for r in short_ok if "setup_ms" in r]
            ttfbs = [r["ttfb_ms"] for r in short_ok if "ttfb_ms" in r]
            totals = [r["total_ms"] for r in short_ok if "total_ms" in r]
            accepts = [r["socks_accept_ms"] for r in short_ok if "socks_accept_ms" in r]
            attempt_res["short"] = {
                "errors": error_summary(short_rows),
                "socks_accept_ms": stats_block(accepts),
                "setup_ms": stats_block(setups),
                "ttfb_ms": stats_block(ttfbs),
                "total_ms": stats_block(totals),
                "cpu_sec": short_cpu,
                "cpu_us_per_conn": (short_cpu * 1e6 / len(short_rows)) if short_rows else None,
                "down_bytes": sum(r.get("recv_bytes", 0) for r in short_rows),
                "up_bytes": sum(r.get("bytes_sent", 0) for r in short_rows),
            }
            # 1 MiB stats
            mib_ok = [r for r in mib_rows if r.get("status") == "ok"]
            speeds = []
            transfer_times = []
            for r in mib_ok:
                t = r.get("request_ms")
                if t and t > 0:
                    transfer_times.append(t)
                    speeds.append(r["body_bytes"] * 8 / (t / 1e3) / 1e6)
            attempt_res["mib"] = {
                "errors": error_summary(mib_rows),
                "runs": args.mib_runs,
                "mbps": median_iqr(speeds),
                "transfer_ms": median_iqr(transfer_times),
                "samples_mbps": speeds,
                "body_bytes": sum(r.get("body_bytes", 0) for r in mib_rows),
                "down_bytes": sum(r.get("recv_bytes", 0) for r in mib_rows),
                "up_bytes": sum(r.get("bytes_sent", 0) for r in mib_rows),
                "cpu_sec": mib_cpu,
            }
            # steady stats
            steady_ok = [r for r in steady_rows if r.get("status") == "ok"]
            s_ttfb = [r["ttfb_ms"] for r in steady_ok if "ttfb_ms" in r]
            steady_down = sum(r.get("recv_bytes", 0) for r in steady_rows)
            steady_up = sum(r.get("bytes_sent", 0) for r in steady_rows)
            steady_body = sum(r.get("body_bytes", 0) for r in steady_rows)
            attempt_res["steady"] = {
                "duration_s": steady_elapsed,
                "threads": args.steady_threads,
                "errors": error_summary(steady_rows),
                "ttfb_ms": stats_block(s_ttfb),
                "mbps_payload": (steady_body * 8 / steady_elapsed / 1e6) if steady_elapsed > 0 else None,
                "mbps_wire": ((steady_down + steady_up) * 8 / steady_elapsed / 1e6) if steady_elapsed > 0 else None,
                "body_bytes": steady_body,
                "down_bytes": steady_down,
                "up_bytes": steady_up,
                "cpu_sec": steady_cpu,
            }
            # combined throughput CPU per MiB
            down_total = attempt_res["mib"]["down_bytes"] + steady_down
            up_total = attempt_res["mib"]["up_bytes"] + steady_up
            cpu_tp = mib_cpu + steady_cpu
            mib_total = (down_total + up_total) / 1048576.0
            attempt_res["cpu"] = {
                "throughput_cpu_sec": cpu_tp,
                "throughput_down_mib": down_total / 1048576.0,
                "throughput_up_mib": up_total / 1048576.0,
                "us_per_mib_both": (cpu_tp * 1e6 / mib_total) if mib_total > 0 else None,
                "us_per_mib_down": (cpu_tp * 1e6 / (down_total / 1048576.0)) if down_total > 0 else None,
                "short_cpu_sec": short_cpu,
                "total_cpu_sec": ((cpu_end - cpu0) / HZ) if cpu0 is not None and cpu_end is not None else None,
            }
            attempt_res["memory"] = {
                "warm_rss_mib": mem_warm.get("rss_mib"),
                "warm_hwm_mib": mem_warm.get("hwm_mib"),
                "end_rss_mib": mem_end.get("rss_mib"),
                "end_hwm_mib": mem_end.get("hwm_mib"),
            }
            res["attempts"].append(attempt_res)
            res.update(attempt_res)
            res["variant"] = variant
            if reliable:
                break
            if attempt <= args.retries:
                log(f"  {variant}: io.pressure max {max_pressure:.1f} > {PRESSURE_LIMIT:g} — retry {attempt + 1}")
        finally:
            closed = True
            if proc is not None:
                closed = stop_client(proc, logf, cfg_path, log_path, port)
            try:
                mon.stop()
            except Exception:
                pass
            if "attempt_res" in locals():
                attempt_res["port_closed_after"] = closed
                if res.get("attempts"):
                    res["attempts"][-1]["port_closed_after"] = closed
                res["port_closed_after"] = closed
                if closed is False:
                    log(f"  WARNING: port {port} still listening after cleanup")
        if not reliable and attempt <= args.retries:
            continue
        break
    # drop private port detail from stored result
    for a in res.get("attempts", []):
        a.pop("port", None)
    res.pop("port", None)
    return res


# ------------------------------------------------------------------ summary ---

def fmt(v, nd=2):
    if v is None:
        return "—"
    if isinstance(v, float):
        if v != v:
            return "nan"
        return f"{v:.{nd}f}"
    return str(v)


def ratio(a, b):
    if a is None or b is None or b == 0:
        return None
    return a / b


def write_summary(results, outdir, args, mark):
    lines = []
    lines.append("# SvWin vs Xray head-to-head — сырые результаты стенда\n")
    lines.append(f"Дата: {time.strftime('%Y-%m-%d %H:%M:%S')} · "
                 f"Xray: `{args.xray}` · SvWin: `{args.desktop}`")
    lines.append(f"Bypass mark из `ip rule`: {mark:#x}; "
                 f"short={args.short}, 1MiB runs={args.mib_runs}, "
                 f"steady={args.steady}s × {args.steady_threads} потоков.\n")
    lines.append("## Сводка по серверам\n")
    lines.append("| Сервер | Тип | Клиент | Rel | ok short | setup p50/p95/p99, мс | TTFB p50/p95/p99, мс | total p50/p95/p99, мс | 1МиБ Мбит/с med [IQR] | CPU µs/МиБ | RSS/HWM MiB | steady p99 TTFB, мс | steady Мбит/с | steady err | ошибки |")
    lines.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    for key, sres in results["servers"].items():
        for variant in ("svwin", "xray"):
            r = sres.get(variant, {})
            if not r or "short" not in r:
                lines.append(f"| {sres.get('label', key)} | {sres.get('type', '')} | {variant} | — | — | — | — | — | — | — | — | — | — | — | {r.get('start_error', r.get('error', 'нет данных'))} |")
                continue
            sh = r["short"]
            st = r["short"]["errors"]
            rel = "да" if r.get("reliable") else f"НЕТ ({fmt(r.get('pressure_max_some10'), 1)}%)"
            setup = sh["setup_ms"]
            ttfb = sh["ttfb_ms"]
            tot = sh["total_ms"]
            mib = r["mib"]
            mb = r["mib"]["mbps"]
            mem = r["memory"]
            stm = r["steady"]
            ste = stm["errors"]
            err_txt = ", ".join(f"{k}:{v}" for k, v in sorted(st["classes"].items()) if k != "ok") or "—"
            lines.append(
                f"| {sres['label']} | {sres['type']} | {variant} | {rel} | "
                f"{st['ok']}/{st['requests']} | "
                f"{fmt(setup['p50'])}/{fmt(setup['p95'])}/{fmt(setup['p99'])} | "
                f"{fmt(ttfb['p50'])}/{fmt(ttfb['p95'])}/{fmt(ttfb['p99'])} | "
                f"{fmt(tot['p50'])}/{fmt(tot['p95'])}/{fmt(tot['p99'])} | "
                f"{fmt(mb['median'])} [{fmt(mb['q25'])}, {fmt(mb['q75'])}] | "
                f"{fmt(r['cpu'].get('us_per_mib_both'), 1)} | "
                f"{fmt(mem.get('warm_rss_mib'), 1)}/{fmt(mem.get('warm_hwm_mib'), 1)} | "
                f"{fmt(stm['ttfb_ms']['p99'])} | {fmt(stm['mbps_payload'])} | "
                f"{ste['requests'] - ste['ok']}/{ste['requests']} | {err_txt} |")
    lines.append("\n## Отношения SvWin / Xray\n")
    lines.append("| Сервер | setup p50 | TTFB p50 | total p50 | 1МиБ Мбит/с | CPU µs/МиБ | RSS | steady p99 TTFB | steady Мбит/с |")
    lines.append("|---|---|---|---|---|---|---|---|---|")
    for key, sres in results["servers"].items():
        a = sres.get("svwin", {})
        b = sres.get("xray", {})
        if "short" not in a or "short" not in b:
            continue
        def rt(xa, xb):
            v = ratio(xa, xb)
            return "—" if v is None else f"{v:.2f}×"
        lines.append(
            f"| {sres['label']} | {rt(a['short']['setup_ms']['p50'], b['short']['setup_ms']['p50'])} | "
            f"{rt(a['short']['ttfb_ms']['p50'], b['short']['ttfb_ms']['p50'])} | "
            f"{rt(a['short']['total_ms']['p50'], b['short']['total_ms']['p50'])} | "
            f"{rt(a['mib']['mbps']['median'], b['mib']['mbps']['median'])} | "
            f"{rt(a['cpu'].get('us_per_mib_both'), b['cpu'].get('us_per_mib_both'))} | "
            f"{rt(a['memory'].get('warm_rss_mib'), b['memory'].get('warm_rss_mib'))} | "
            f"{rt(a['steady']['ttfb_ms']['p99'], b['steady']['ttfb_ms']['p99'])} | "
            f"{rt(a['steady']['mbps_payload'], b['steady']['mbps_payload'])} |")
    lines.append("\n## Измеренные детали\n")
    for key, sres in results["servers"].items():
        lines.append(f"### {sres['label']} ({sres['type']}, `{key}`)\n")
        for variant in ("svwin", "xray"):
            r = sres.get(variant, {})
            if "short" not in r:
                lines.append(f"- **{variant}**: нет данных ({r.get('error', 'start error')})")
                continue
            sh = r["short"]
            lines.append(
                f"- **{variant}** (попытка {r.get('attempt')}, "
                f"reliable={'да' if r.get('reliable') else 'НЕТ'}): "
                f"load before/after {fmt(r['load_before'][0],2)}/{fmt(r['load_after'][0],2)}, "
                f"io.pressure some10 before/max/after "
                f"{fmt(r['pressure_before'].get('some10'),1)}/{fmt(r['pressure_max_some10'],1)}/"
                f"{fmt(r['pressure_after'].get('some10'),1)}%; "
                f"short errors {sh['errors']['statuses']}; "
                f"socks_accept p50 {fmt(sh['socks_accept_ms']['p50'],3)} мс; "
                f"1МиБ samples {[round(x,2) for x in r['mib']['samples_mbps']]} Мбит/с, "
                f"body {r['mib']['body_bytes']} B, transfer_ms {fmt(r['mib']['transfer_ms']['median'])}, "
                f"errors {r['mib']['errors']['statuses']}; "
                f"steady: {r['steady']['errors']['requests']} запросов, "
                f"errors {r['steady']['errors']['statuses']}, "
                f"TTFB p50/p95/p99 {fmt(r['steady']['ttfb_ms']['p50'])}/"
                f"{fmt(r['steady']['ttfb_ms']['p95'])}/{fmt(r['steady']['ttfb_ms']['p99'])} мс, "
                f"payload {r['steady']['body_bytes']} B за {fmt(r['steady']['duration_s'],1)} с; "
                f"CPU short {fmt(r['cpu']['short_cpu_sec'],3)} с "
                f"({fmt(sh['cpu_us_per_conn'],1)} µs/conn), "
                f"throughput CPU {fmt(r['cpu']['throughput_cpu_sec'],3)} с на "
                f"{fmt(r['cpu']['throughput_down_mib'],2)} МиБ вниз + "
                f"{fmt(r['cpu']['throughput_up_mib'],3)} МиБ вверх; "
                f"RSS/HWM warm {fmt(r['memory']['warm_rss_mib'],1)}/"
                f"{fmt(r['memory']['warm_hwm_mib'],1)} MiB, end "
                f"{fmt(r['memory']['end_rss_mib'],1)}/{fmt(r['memory']['end_hwm_mib'],1)} MiB; "
                f"порт закрыт после stop: {r.get('port_closed_after')}.")
    text = "\n".join(lines) + "\n"
    (outdir / "summary.md").write_text(text)
    return text


# --------------------------------------------------------------------- main ---

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--profiles", default=DEFAULT_PROFILES,
                    help="comma-separated source:index list")
    ap.add_argument("--list", action="store_true", help="list available profile keys")
    ap.add_argument("--desktop", default=str(binary("svwin-desktop")))
    ap.add_argument("--xray", default="/opt/happ/bin/core/xray")
    ap.add_argument("--short", type=int, default=200)
    ap.add_argument("--mib-runs", type=int, default=5)
    ap.add_argument("--steady", type=float, default=60.0)
    ap.add_argument("--steady-threads", type=int, default=2)
    ap.add_argument("--request-timeout", type=float, default=10.0)
    ap.add_argument("--download-timeout", type=float, default=45.0)
    ap.add_argument("--retries", type=int, default=1)
    ap.add_argument("--pressure-wait", type=float, default=90.0,
                    help="seconds to wait for io.pressure <= 20 before a variant")
    ap.add_argument("--out", default=None)
    ap.add_argument("--target-host", default="example.com")
    ap.add_argument("--target-port", type=int, default=80)
    ap.add_argument("--target-path", default="/")
    ap.add_argument("--mib-url", default="http://cachefly.cachefly.net/1mb.test")
    ap.add_argument("--svwin-arg", action="append", default=[],
                    help="extra SvWin desktop argument (repeatable), e.g. "
                         "--svwin-arg=--socks-lazy-reply")
    args = ap.parse_args()

    if not Path(args.desktop).exists():
        raise SystemExit(f"svwin-desktop not found: {args.desktop}")
    if not Path(args.xray).exists():
        raise SystemExit(f"xray not found: {args.xray}")

    mark = detect_bypass_mark()
    profiles = load_profiles(mark)
    if args.list:
        for key in sorted(profiles, key=lambda k: (k.split(":")[0], int(k.split(":")[1]))):
            out = profiles[key]
            print(f"{key:12s} {profile_type(out):30s} {profile_label(key, out)}")
        return

    missing = [k for k in args.profiles.split(",") if k.strip() not in profiles]
    if missing:
        raise SystemExit(f"profiles not found: {', '.join(missing)}")

    # Targets are resolved once on the host; both clients see numeric targets.
    target_ip = socket.gethostbyname(args.target_host)
    mu = urllib.parse.urlparse(args.mib_url)
    mib_host = mu.hostname
    mib_port = mu.port or 80
    mib_path = mu.path or "/"
    if mu.query:
        mib_path += "?" + mu.query
    mib_ip = socket.gethostbyname(mib_host)

    stamp = time.strftime("%Y%m%d-%H%M%S")
    outdir = Path(args.out) if args.out else (ROOT / "dist" / "head2head" / stamp)
    outdir.mkdir(parents=True, exist_ok=True)
    workdir = ROOT / "dist" / "priv" / f"head2head-work-{os.getpid()}"
    workdir.mkdir(parents=True, exist_ok=True)
    os.chmod(workdir, 0o700)
    settings_path = prepare_settings(workdir, mark)

    log(f"bypass mark from ip rule: {mark:#x}")
    log(f"targets: short {args.target_host}:{args.target_port} ({target_ip}), "
        f"1MiB {mib_host}:{mib_port} ({mib_ip})")
    log(f"profiles: {len(args.profiles.split(','))}; out: {outdir}")

    results = {
        "timestamp": stamp,
        "xray": args.xray,
        "desktop": args.desktop,
        "bypass_mark": mark,
        "params": {
            "short": args.short, "mib_runs": args.mib_runs,
            "steady": args.steady, "steady_threads": args.steady_threads,
            "request_timeout": args.request_timeout,
            "download_timeout": args.download_timeout,
            "retries": args.retries,
            "pressure_wait": args.pressure_wait,
            "target": f"{args.target_host}:{args.target_port}{args.target_path}",
            "mib_url_host": mib_host + ":" + str(mib_port) + mib_path,
            "svwin_arg": args.svwin_arg,
        },
        "servers": {},
    }

    try:
        for si, key in enumerate([k.strip() for k in args.profiles.split(",")]):
            out = profiles[key]
            label = profile_label(key, out)
            ptype = profile_type(out)
            log(f"=== {key} {label} ({ptype}) ===")
            sres = {"label": label, "type": ptype}
            order = ["svwin", "xray"] if si % 2 == 0 else ["xray", "svwin"]
            for variant in order:
                log(f"  {variant}: start")
                before = read_pressure()
                log(f"  {variant}: io.pressure some10={fmt(before.get('some10'),1)}% "
                    f"load={fmt(read_loadavg()[0],2)}")
                try:
                    r = run_variant(variant, out, args, workdir, settings_path, mark,
                                    target_ip, args.target_host, args.target_port,
                                    args.target_path, mib_ip, mib_host, mib_port, mib_path)
                except KeyboardInterrupt:
                    raise
                except Exception as err:
                    r = {"variant": variant, "error": f"{type(err).__name__}: {err}"}
                    log(f"  {variant}: ERROR {r['error']}")
                sres[variant] = r
                if "short" in r:
                    sh = r["short"]
                    log(f"  {variant}: ok={sh['errors']['ok']}/{sh['errors']['requests']} "
                        f"setup p50/p95/p99={fmt(sh['setup_ms']['p50'],1)}/{fmt(sh['setup_ms']['p95'],1)}/{fmt(sh['setup_ms']['p99'],1)}ms "
                        f"ttfb p50/p95/p99={fmt(sh['ttfb_ms']['p50'],1)}/{fmt(sh['ttfb_ms']['p95'],1)}/{fmt(sh['ttfb_ms']['p99'],1)}ms "
                        f"total p50={fmt(sh['total_ms']['p50'],1)}ms "
                        f"1MiB med={fmt(r['mib']['mbps']['median'],2)}Mbps "
                        f"CPU={fmt(r['cpu'].get('us_per_mib_both'),1)}us/MiB "
                        f"RSS={fmt(r['memory'].get('warm_rss_mib'),1)}MiB "
                        f"steady p99={fmt(r['steady']['ttfb_ms']['p99'],1)}ms "
                        f"err={r['steady']['errors']['requests'] - r['steady']['errors']['ok']} "
                        f"pressureMax={fmt(r.get('pressure_max_some10'),1)}% "
                        f"reliable={'yes' if r.get('reliable') else 'NO'}")
                # checkpoint after each variant
                results["servers"][key] = sres
                (outdir / "results.json").write_text(json.dumps(results, indent=1, ensure_ascii=False))
            results["servers"][key] = sres
        results["load_after_all"] = read_loadavg()
        results["pressure_after_all"] = read_pressure()
        (outdir / "results.json").write_text(json.dumps(results, indent=1, ensure_ascii=False))
        write_summary(results, outdir, args, mark)
        log(f"written {outdir}/results.json and summary.md")
    finally:
        cleanup_all()
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    main()
