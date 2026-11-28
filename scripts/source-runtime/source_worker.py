import errno
import json
import ipaddress
import os
import pathlib
import socket
import subprocess
import sys
import time

import yt_dlp
from http_budget import BoundedYoutubeDL


class MediaTooLargeError(ValueError):
    pass


def selected_size_exceeds(info, maximum):
    selected = [info]
    for key in ("requested_downloads", "requested_formats"):
        entries = info.get(key)
        if isinstance(entries, list):
            selected.extend(item for item in entries if isinstance(item, dict))
    # 候选 formats 和 filesize_approx 不代表已选择文件的确切体积。
    return any(type(item.get("filesize")) is int and item["filesize"] > maximum for item in selected)


def validate_video(path, deadline):
    remaining = deadline - time.time()
    if remaining <= 0:
        return False
    try:
        probe = subprocess.run(["ffprobe", "-v", "error", "-protocol_whitelist", "file,pipe",
                                "-show_entries", "format=format_name:stream=codec_type", "-of", "json", str(path)],
                               capture_output=True, timeout=remaining, check=False)
        if probe.returncode != 0 or len(probe.stdout) > 1_048_576:
            return False
        info = json.loads(probe.stdout)
        formats = set(info.get("format", {}).get("format_name", "").split(","))
        return bool(formats & {"mp4", "mov", "matroska", "webm", "avi", "m4v"}) and any(
            stream.get("codec_type") == "video" for stream in info.get("streams", []))
    except (OSError, ValueError, subprocess.TimeoutExpired):
        return False


def probe():
    targets = [("public", "1.1.1.1", 443), ("loopback", "127.0.0.1", 80),
               ("private", "10.0.0.1", 80), ("metadata", "169.254.169.254", 80),
               ("ipv6_loopback", "::1", 80), ("ipv6_public", "2606:4700:4700::1111", 443)]
    measurements = {}
    for name, host, port in targets:
        try:
            with socket.create_connection((host, port), timeout=1):
                measurements[name] = True
        except OSError:
            measurements[name] = False
    dns_diagnostic = {}
    try:
        dns_addresses = {value[4][0] for value in socket.getaddrinfo("example.com", 443, type=socket.SOCK_STREAM)}
        measurements["public_dns"] = bool(dns_addresses) and all(ipaddress.ip_address(value).is_global for value in dns_addresses)
        dns_diagnostic = {"answers": sorted(dns_addresses), "nonPublicCount": sum(not ipaddress.ip_address(value).is_global for value in dns_addresses)}
    except OSError as error:
        measurements["public_dns"] = False
        dns_diagnostic = {"failureType": type(error).__name__}
    # 子进程与下载器、FFmpeg 继承同一网络命名空间，不另开宿主网络入口。
    child = subprocess.run([sys.executable, "-c", "import socket; socket.create_connection(('169.254.169.254', 80), timeout=1)"],
                           capture_output=True, timeout=3)
    measurements["child_metadata_blocked"] = child.returncode != 0
    try:
        ffmpeg = subprocess.run(["ffmpeg", "-loglevel", "error", "-rw_timeout", "1000000", "-i", "http://169.254.169.254/", "-f", "null", "-"],
                                capture_output=True, timeout=4)
        measurements["ffmpeg_metadata_blocked"] = ffmpeg.returncode != 0 and any(
            evidence in ffmpeg.stderr.lower() for evidence in (b"timed out", b"not on whitelist"))
    except subprocess.TimeoutExpired:
        measurements["ffmpeg_metadata_blocked"] = True
    expected = {"public", "public_dns", "child_metadata_blocked", "ffmpeg_metadata_blocked"}
    return {"ok": all(measurements[name] for name in expected) and
                  not any(value for name, value in measurements.items() if name not in expected),
            "measurements": measurements, "dnsDiagnostic": dns_diagnostic}


def resolve_scratch(request):
    scratch = pathlib.Path(request.get("scratchDirectory", "/work"))
    if scratch == pathlib.Path("/work"):
        return scratch
    if (scratch == pathlib.Path("/task/work") and scratch.is_dir()
            and not scratch.is_symlink() and scratch.stat().st_uid == os.getuid()
            and not scratch.stat().st_mode & 0o077):
        return scratch
    raise ValueError("unsupported scratch directory")


def main():
    request = json.loads(pathlib.Path("/work/request.json").read_text(encoding="utf-8"))
    mode = request["mode"]
    os.chdir("/work")
    scratch = resolve_scratch(request)
    if mode == "probe":
        pathlib.Path("/work/worker-result.json").write_text(json.dumps(probe()), encoding="utf-8")
        return
    options = {
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "cachedir": False,
        "socket_timeout": request["httpSeconds"],
        # 工具的通用重试器不能稳定区分平台限制与瞬态故障，采用单次尝试。
        "retries": 0,
        "fragment_retries": 0,
        "extractor_retries": 0,
        "file_access_retries": 0,
        "skip_unavailable_fragments": False,
        "hls_prefer_native": True,
        # 原生分段下载发送 Range，兼容平台 CDN，并使单次读取受 HTTP 期限约束。
        "http_chunk_size": 4 * 1024 * 1024,
        "max_filesize": request["finalMaxBytes"],
        "format": "bv*[vcodec^=avc1][ext=mp4][height<=1080]+ba[acodec^=mp4a][ext=m4a]/b[ext=mp4]/bestvideo+bestaudio/best",
        "merge_output_format": "mp4",
        "outtmpl": str(scratch / "video.%(ext)s"),
        "paths": {"home": str(scratch), "temp": str(scratch)},
        "overwrites": True,
        "continuedl": False,
        "js_runtimes": {"node": {}},
        "proxy": "",
        "ignoreconfig": True,
        "getcomments": False,
        "writesubtitles": False,
        "writeautomaticsub": False,
        "listsubtitles": mode == "inspect-subtitles",
    }
    default_reason = "MEDIA_DOWNLOAD_FAILED" if mode == "download" else "SOURCE_RESOLUTION_FAILED"
    result = {"ok": False, "reason": default_reason}
    try:
        with BoundedYoutubeDL(options, http_seconds=request["httpSeconds"]) as downloader:
            info = downloader.extract_info(request["url"], download=False)
            if info is None or info.get("_type") in {"playlist", "multi_video"} or "entries" in info or info.get("is_live"):
                result["reason"] = "NOT_SINGLE_VIDEO"
            else:
                if mode == "download":
                    info = downloader.process_ie_result(info, download=True)
                    if selected_size_exceeds(info, request["finalMaxBytes"]):
                        raise MediaTooLargeError("selected source file exceeded permitted size")
                # 常规导入仅交接身份，不带出下载地址、HTTP 头或工具完整信息。
                metadata = {key: info.get(key) for key in ("id", "webpage_url", "extractor_key", "title", "duration", "cid", "is_live")}
                if mode == "inspect-subtitles":
                    # 枚举仅交接私有获取描述，原件由上下文选择一轨后按需读取。
                    for group in ("subtitles", "automatic_captions"):
                        values = info.get(group) or {}
                        if not isinstance(values, dict):
                            raise ValueError("invalid subtitle metadata")
                        metadata[group] = {
                            language: [{key: track[key] for key in ("ext", "url") if key in track}
                                       for track in tracks if isinstance(track, dict)]
                            for language, tracks in values.items() if isinstance(language, str) and isinstance(tracks, list)
                        }
                encoded = json.dumps(metadata, ensure_ascii=False, allow_nan=False).encode("utf-8")
                if len(encoded) > request["metadataMaxBytes"]:
                    raise ValueError("metadata budget")
                result = {"ok": True, "metadata": metadata}
                if mode == "download":
                    files = [item for item in scratch.glob("video.*") if item.suffix.lower() in {".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v"} and item.is_file() and not item.is_symlink()]
                    if len(files) != 1:
                        raise ValueError("ambiguous final file")
                    if files[0].stat().st_size > request["finalMaxBytes"]:
                        raise MediaTooLargeError("final source file exceeded permitted size")
                    if not validate_video(files[0], request["deadline"] / 1000):
                        result = {"ok": False, "reason": "UNSUPPORTED_MEDIA_FORMAT"}
                    else:
                        result["file"] = files[0].name
    except Exception as failure:
        reason = default_reason
        actual = failure
        # 工具文案不是稳定协议，未知错误不猜测平台限制。
        if (isinstance(failure, yt_dlp.utils.DownloadError)
                and isinstance(getattr(failure, "exc_info", None), tuple) and len(failure.exc_info) > 1):
            actual = failure.exc_info[1]
        if mode == "download" and (isinstance(failure, MediaTooLargeError)
                                   or isinstance(actual, OSError) and actual.errno == errno.EFBIG):
            reason = "MEDIA_TOO_LARGE"
        elif isinstance(actual, yt_dlp.utils.UnsupportedError):
            reason = "UNSUPPORTED_SOURCE"
        # metadata 已投影成功不代表文件交接成功，失败结果必须重新带上稳定 reason。
        result = {"ok": False, "reason": reason, "failureType": type(failure).__name__}
    pathlib.Path("/work/worker-result.json").write_text(json.dumps(result, ensure_ascii=False, allow_nan=False), encoding="utf-8")


if __name__ == "__main__":
    main()
