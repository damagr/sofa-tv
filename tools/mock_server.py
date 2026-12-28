#!/usr/bin/env python3
"""Servidor Xtream simulado para probar la app. Usuario demo, contraseña demo.
Uso: python3 tools/mock_server.py [puerto]   (desde el emulador: http://10.0.2.2:8880)"""
import base64, json, os, subprocess, sys, tempfile, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

CATS = {"live": ["ES | TDT", "ES | Deportes", "FR | Général", "[DE] Sport", "Kids"],
        "vod": ["ES | Estrenos", "PELICULAS DE ACCION", "EN | Movies", "ES | Cine Latino", "CIMA ES"],
        "series": ["ES | Series", "EN | Series", "SRS ES"]}
DIR = tempfile.mkdtemp(prefix="mockiptv")

def make(path, secs, fmt):
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"testsrc2=s=1280x720:r=25:d={secs}",
                    "-f", "lavfi", "-i", f"sine=440:d={secs}", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-g", "50", "-c:a", "aac", "-f", fmt, path], check=True)

def cats(k): return [{"category_id": str(i + 1), "category_name": n, "parent_id": 0} for i, n in enumerate(CATS[k])]

def items(k, cat):
    n = 40 if k != "series" else 6
    out = []
    for i in range(1, n + 1):
        ident, name = int(cat) * 1000 + i, f"{CATS[k][int(cat) - 1].split('|')[-1].strip()} {i}"
        out.append({"num": i, "name": name, "category_id": cat, "series_id": ident, "cover": "", "last_modified": str(1790000000 + i), "genre": ["Action & Adventure", "Acción y aventura, Drama", "Comedia"][i % 3]} if k == "series" else
                   {"num": i, "name": name, "stream_id": ident, "stream_icon": None, "category_id": cat, "container_extension": "mp4", "added": str(1790000000 + i)})
    return out

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): print(self.command, urlparse(self.path).path, parse_qs(urlparse(self.path).query).get("action", ""), flush=True)
    def js(self, o):
        b = json.dumps(o).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        u = urlparse(self.path); q = {k: v[0] for k, v in parse_qs(u.query).items()}
        if u.path == "/player_api.php":
            if (q.get("username"), q.get("password")) != ("demo", "demo"): return self.js({"user_info": {"auth": 0}})
            a, c = q.get("action"), q.get("category_id", "1")
            now = int(time.time())
            return self.js({
                None: lambda: {"user_info": {"auth": 1, "status": "Active"}, "server_info": {}},
                "get_live_categories": lambda: cats("live"), "get_vod_categories": lambda: cats("vod"), "get_series_categories": lambda: cats("series"),
                "get_live_streams": lambda: items("live", c), # como algunos paneles reales: ignora category_id
                "get_vod_streams": lambda: [x for i in range(len(CATS["vod"])) for x in items("vod", str(i + 1))], "get_series": lambda: items("series", c),
                "get_vod_info": lambda: {"info": {"audio": {"tags": {"language": ["spa", "eng", "und"][int(q["vod_id"]) % 3]}}, "genre": ["Terror, Suspense", "Comedia / Drama", ""][int(q["vod_id"]) % 3], "plot": "Película de prueba con carta de ajuste."}},
                "get_short_epg": lambda: {"epg_listings": [{"title": base64.b64encode(t.encode()).decode(), "start_timestamp": str(now + i * 3600)} for i, t in enumerate(["Programa de ahora", "Programa siguiente"])]},
                "get_series_info": lambda: {"info": {"plot": "Serie de prueba."}, "episodes": {str(s): [
                    {"id": str(int(q["series_id"]) * 100 + s * 10 + e), "episode_num": e, "title": f"Capítulo {e}", "container_extension": "mp4", "info": []} for e in range(1, 5)] for s in (1, 2)}},
            }.get(a, lambda: [])())
        if u.path == "/n/gets.php":
            if q.get("user") != "demo2": return self.send_error(404)
            host = self.headers["Host"]; out = ["#EXTM3U"]
            for i in range(1, 31): out += [f'#EXTINF:-1 tvg-logo="" group-title="[ES] TDT",Canal {i}', f"http://{host}/live/d/d/{i}.ts?h=x"]
            for i in range(1, 31): out += [f'#EXTINF:-1 group-title="CIMA ES",Peli {i}', f"http://{host}/movie/d/d/{i}.mp4"]
            for s in range(1, 3):
                for e in range(1, 11): out += [f'#EXTINF:-1 group-title="SRS-ESP",Mi Serie S{s:02} E{e:02}', f"http://{host}/series/d/d/{s * 100 + e}.mp4"]
            b = "\n".join(out).encode()
            self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); return self.wfile.write(b)
        if u.path == "/live/demo/demo/1002.ts": return self.send_error(403)
        if u.path.startswith("/live/") and u.path.endswith(".ts"): return self.file("live.ts", "video/mp2t")
        if u.path.startswith(("/movie/", "/series/")): return self.file("vod.mp4", "video/mp4")
        self.send_error(404)
    def file(self, name, mime):
        p = os.path.join(DIR, name); size = os.path.getsize(p); start, end = 0, size - 1
        r = self.headers.get("Range")
        if r:
            a, _, b = r.removeprefix("bytes=").partition("-"); start = int(a or 0); end = int(b) if b else end
        self.send_response(206 if r else 200); self.send_header("Content-Type", mime); self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1))
        if r: self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        with open(p, "rb") as f:
            f.seek(start); left = end - start + 1
            try:
                while left > 0:
                    d = f.read(min(65536, left)); self.wfile.write(d); left -= len(d)
            except (BrokenPipeError, ConnectionResetError): self.close_connection = True

if __name__ == "__main__":
    make(f"{DIR}/live.ts", 300, "mpegts"); make(f"{DIR}/vod.mp4", 180, "mp4")
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8880
    print("Listo en", port, flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), H).serve_forever()
