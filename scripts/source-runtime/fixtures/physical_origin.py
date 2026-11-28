import argparse
import base64
import hashlib
import http.server
import json
import pathlib
import struct
import subprocess
import sys
import threading
import time
import urllib.parse

sys.path.insert(0, "/opt")

PUBLIC = "93.184.216.34"
PORT = 18080
PATTERN = bytes(range(256)) * 4096
STATE = pathlib.Path("/tmp/physical-origin.json")
EVENTS = pathlib.Path("/tmp/physical-origin-events.jsonl")


def repeated(offset, count):
    while count:
        size = min(count, len(PATTERN) - offset % len(PATTERN))
        yield PATTERN[offset % len(PATTERN):offset % len(PATTERN) + size]
        offset += size
        count -= size


def padded_video(seed, size, offset, count):
    if size < len(seed) + 8 or size - len(seed) >= 2 ** 32:
        raise ValueError("invalid MP4 padding size")
    prefix = seed + struct.pack("!I4s", size - len(seed), b"free")
    if offset < len(prefix):
        block = prefix[offset:min(len(prefix), offset + count)]
        yield block
        offset += len(block)
        count -= len(block)
    yield from repeated(max(0, offset - len(prefix)), count)


def generate_seed(path, audio=False):
    arguments = ["ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                 "anullsrc=r=44100:cl=mono" if audio else "color=s=16x16:d=0.2",
                 "-t", "0.2", "-y", str(path)]
    subprocess.run(arguments, check=True, timeout=30, capture_output=True)
    return path.read_bytes()


def serve():
    video = generate_seed(pathlib.Path("/tmp/physical-video.mp4"))
    audio = generate_seed(pathlib.Path("/tmp/physical-audio.m4a"), audio=True)
    lock = threading.Lock()

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *arguments):
            pass

        def do_GET(self):
            parsed = urllib.parse.urlsplit(self.path)
            query = urllib.parse.parse_qs(parsed.query)
            if parsed.path == "/video.mp4":
                total = int(query["size"][0])
                blocks = lambda offset, count: padded_video(video, total, offset, count)
                content_type = "video/mp4"
            elif parsed.path in {"/merge-video.mp4", "/merge-audio.m4a"}:
                body = video if parsed.path.endswith(".mp4") else audio
                total = len(body)
                blocks = lambda offset, count: [body[offset:offset + count]]
                content_type = "video/mp4" if parsed.path.endswith(".mp4") else "audio/mp4"
            elif parsed.path == "/maximum-video.mp4":
                media = pathlib.Path("/proof-input/video.mp4")
                total = media.stat().st_size
                def blocks(offset, count):
                    with media.open("rb") as source:
                        source.seek(offset)
                        while count:
                            block = source.read(min(count, 1024 * 1024))
                            if not block:
                                raise EOFError("truncated fixture")
                            count -= len(block)
                            yield block
                content_type = "video/mp4"
            elif parsed.path == "/bytes":
                total = int(query["size"][0])
                initial = int(query.get("offset", ["0"])[0])
                blocks = lambda offset, count: repeated(initial + offset, count)
                content_type = "application/octet-stream"
            else:
                self.send_error(404)
                return
            if total <= 0 or total > 2 ** 31 + 1:
                self.send_error(400)
                return
            start, end = 0, total - 1
            header = self.headers.get("Range")
            if query.get("range") == ["0"]:
                header = None
            if header:
                try:
                    first, last = header.removeprefix("bytes=").split("-", 1)
                    start = int(first)
                    end = min(int(last) if last else total - 1, total - 1)
                    if not header.startswith("bytes=") or not 0 <= start <= end < total:
                        raise ValueError("invalid range")
                except ValueError:
                    self.send_error(416)
                    return
            self.send_response(206 if header else 200)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(end - start + 1))
            self.send_header("Accept-Ranges", "bytes")
            if header:
                self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
            self.end_headers()
            sent = 0
            digest = hashlib.sha256()
            failure = None
            try:
                for block in blocks(start, end - start + 1):
                    self.wfile.write(block)
                    digest.update(block)
                    sent += len(block)
                self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError) as error:
                failure = type(error).__name__
            finally:
                record = {"path": parsed.path, "range": header, "start": start, "end": end,
                          "advertisedBytes": total, "writtenBytes": sent,
                          "writtenSha256": digest.hexdigest(), "failureType": failure}
                with lock, EVENTS.open("a", encoding="utf-8") as output:
                    output.write(json.dumps(record) + "\n")

    server = http.server.ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    temporary = STATE.with_suffix(".tmp")
    temporary.write_text(json.dumps({"videoSeed": base64.b64encode(video).decode("ascii"),
                                     "audioBytes": len(audio), "videoBytes": len(video),
                                     "maximumBytes": pathlib.Path("/proof-input/video.mp4").stat().st_size
                                     if pathlib.Path("/proof-input/video.mp4").is_file() else None,
                                     "publicAddress": PUBLIC, "port": PORT}), encoding="utf-8")
    temporary.replace(STATE)
    server.serve_forever()


def setup():
    import source_runtime as runtime

    deadline = time.monotonic() + 30
    while not pathlib.Path("/tmp/physical-worker-ready").exists():
        if time.monotonic() >= deadline:
            raise RuntimeError("production worker gate not reached")
        time.sleep(0.1)
    # 生产 configure 完成后再增加测试路由，否则它会被自动收入拒绝网络。
    rules = runtime.run(["ip", "netns", "exec", "source", "nft", "list", "table", "inet", "frameread"]).stdout
    if b"hook output" not in rules or b"policy drop" not in rules:
        raise RuntimeError("production egress rules missing")
    for command in (["ip", "netns", "add", "physical-origin"],
                    ["ip", "link", "add", "physical-host", "type", "veth", "peer", "name", "physical-job"],
                    ["ip", "link", "set", "physical-job", "netns", "physical-origin"],
                    ["ip", "addr", "add", "10.204.0.1/30", "dev", "physical-host"],
                    ["ip", "link", "set", "physical-host", "up"],
                    ["ip", "-n", "physical-origin", "addr", "add", "10.204.0.2/30", "dev", "physical-job"],
                    ["ip", "-n", "physical-origin", "link", "set", "physical-job", "up"],
                    ["ip", "-n", "physical-origin", "link", "set", "lo", "up"],
                    ["ip", "-n", "physical-origin", "addr", "add", PUBLIC + "/32", "dev", "lo"],
                    ["ip", "route", "add", PUBLIC + "/32", "via", "10.204.0.2"],
                    ["ip", "-n", "physical-origin", "route", "add", "default", "via", "10.204.0.1"]):
        runtime.run(command)
    subprocess.run(["ip", "netns", "exec", "physical-origin", "python", __file__, "serve"], check=True)


def self_test():
    seed = b"small-seed"
    total = 4097
    full = b"".join(padded_video(seed, total, 0, total))
    assert len(full) == total
    assert full[:len(seed)] == seed
    assert struct.unpack("!I4s", full[len(seed):len(seed) + 8]) == (total - len(seed), b"free")
    for first, count in ((0, 1), (0, 19), (8, 32), (17, 80), (total - 1, 1), (123, 2048)):
        assert b"".join(padded_video(seed, total, first, count)) == full[first:first + count]
    assert b"".join(repeated(len(PATTERN) - 2, 6)) == PATTERN[-2:] + PATTERN[:4]
    assert b"".join(repeated(0, 0)) == b""
    try:
        list(padded_video(seed, len(seed), 0, 1))
    except ValueError:
        pass
    else:
        raise AssertionError("invalid MP4 padding accepted")
    print(json.dumps({"helperSelfTest": True, "formalPhysicalLoadExecuted": False}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("setup", "serve", "self-test"))
    try:
        {"setup": setup, "serve": serve, "self-test": self_test}[parser.parse_args().action]()
    except Exception as error:
        pathlib.Path("/tmp/physical-origin-failure.json").write_text(
            json.dumps({"failureType": type(error).__name__, "failure": str(error),
                        "stderr": (getattr(error, "stderr", None) or b"")[:4096].decode("utf-8", errors="replace")}),
            encoding="utf-8")
        raise
