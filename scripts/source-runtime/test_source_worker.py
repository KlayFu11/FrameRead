import errno
import http.server
import json
import os
import pathlib
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock, patch

import source_worker
from source_worker import validate_video


class DownloadedVideoTest(unittest.TestCase):
    def test_actual_video_stream_is_required_even_with_an_mp4_suffix(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "video.mp4"
            path.write_bytes(b"this is not a video")
            self.assertFalse(validate_video(path, time.time() + 10))
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "anullsrc", "-t", "0.1", "-y", str(path)],
                           check=True, timeout=10, capture_output=True)
            self.assertFalse(validate_video(path, time.time() + 10))
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=16x16:d=0.1", "-y", str(path)],
                           check=True, timeout=10, capture_output=True)
            self.assertTrue(validate_video(path, time.time() + 10))


class SourceMetadataTest(unittest.TestCase):
    def inspect(self, info, mode="inspect"):
        request = {"mode": mode, "httpSeconds": 30, "finalMaxBytes": 2147483648,
                   "metadataMaxBytes": 1048576, "url": "https://www.youtube.com/watch?v=abcdefghijk"}
        with patch.object(pathlib.Path, "read_text", return_value=json.dumps(request)), \
                patch.object(pathlib.Path, "write_text") as write, \
                patch.object(source_worker.os, "chdir"), \
                patch.object(source_worker, "BoundedYoutubeDL") as downloader:
            tool = downloader.return_value.__enter__.return_value
            tool.extract_info.return_value = info
            tool.sanitize_info.side_effect = lambda value: value
            source_worker.main()
            tool.extract_info.assert_called_once_with(request["url"], download=False)
            tool.process_ie_result.assert_not_called()
        return json.loads(write.call_args.args[0])

    def test_unneeded_large_caption_material_does_not_reject_single_video_identity(self):
        result = self.inspect({"id": "abcdefghijk", "title": "Public video", "duration": 45,
                               "automatic_captions": {"unused": "x" * 12000000},
                               "http_headers": {"Authorization": "private-test-value"}})
        self.assertTrue(result["ok"])
        self.assertEqual(result["metadata"]["id"], "abcdefghijk")
        self.assertEqual(result["metadata"]["duration"], 45)
        self.assertNotIn("automatic_captions", result["metadata"])
        self.assertNotIn("http_headers", result["metadata"])
        self.assertLessEqual(len(json.dumps(result).encode("utf-8")), 1048576)

    def test_projected_metadata_is_still_bounded_and_requires_finite_values(self):
        for info in ({"id": "abcdefghijk", "title": "界" * 400000},
                     {"id": "abcdefghijk", "duration": float("nan")}):
            with self.subTest(field=next(key for key in info if key != "id")):
                result = self.inspect(info)
                self.assertFalse(result["ok"])
                self.assertEqual(result["reason"], "SOURCE_RESOLUTION_FAILED")

    def test_caption_enumeration_exposes_only_bounded_track_descriptors(self):
        result = self.inspect({"id": "abcdefghijk", "subtitles": {
            "zh-Hans": [{"ext": "vtt", "url": "https://captions.example.com/one?sig=temporary",
                         "http_headers": {"Authorization": "must-not-leave-tool"}}]},
            "automatic_captions": {"en": [{"ext": "json3", "url": "https://captions.example.com/two"}]}}, "inspect-subtitles")
        self.assertTrue(result["ok"])
        self.assertEqual(result["metadata"]["subtitles"]["zh-Hans"][0],
                         {"ext": "vtt", "url": "https://captions.example.com/one?sig=temporary"})
        self.assertNotIn("must-not-leave-tool", json.dumps(result))
        self.assertIn("en", result["metadata"]["automatic_captions"])

    def test_caption_enumeration_does_not_truncate_oversized_metadata_into_success(self):
        result = self.inspect({"id": "abcdefghijk", "subtitles": {
            "en": [{"ext": "vtt", "url": "https://captions.example.com/" + "x" * 1200000}]}}, "inspect-subtitles")
        self.assertFalse(result["ok"])

    def test_download_options_use_task_scratch_while_result_stays_in_work(self):
        request = {"mode": "inspect", "httpSeconds": 30, "finalMaxBytes": 2147483648,
                   "metadataMaxBytes": 1048576, "url": "https://www.youtube.com/watch?v=abcdefghijk",
                   "scratchDirectory": "/task/work"}
        scratch = pathlib.Path("/task/work")
        with patch.object(pathlib.Path, "read_text", return_value=json.dumps(request)), \
                patch.object(pathlib.Path, "write_text") as write, \
                patch.object(source_worker.os, "chdir"), \
                patch.object(source_worker, "resolve_scratch", return_value=scratch), \
                patch.object(source_worker, "BoundedYoutubeDL") as downloader:
            tool = downloader.return_value.__enter__.return_value
            tool.extract_info.return_value = {"id": "abcdefghijk", "title": "Public video"}
            source_worker.main()
            options = downloader.call_args.args[0]
            self.assertEqual(options["outtmpl"], "/task/work/video.%(ext)s")
            self.assertEqual(options["paths"], {"home": "/task/work", "temp": "/task/work"})
            result = json.loads(write.call_args.args[0])
            self.assertTrue(result["ok"])
            self.assertEqual(result["metadata"]["id"], "abcdefghijk")
            self.assertEqual(result["metadata"]["title"], "Public video")


class SourceDownloadFailureTest(unittest.TestCase):
    def download(self, info=None, failure=None, files=(), validation_failure=None, valid=True):
        request = {"mode": "download", "httpSeconds": 30, "finalMaxBytes": 2147483648,
                   "metadataMaxBytes": 1048576, "url": "https://fixture.invalid/video",
                   "deadline": int((time.time() + 30) * 1000)}
        info = {"id": "download-fixture"} if info is None else info
        with patch.object(pathlib.Path, "read_text", return_value=json.dumps(request)), \
                patch.object(pathlib.Path, "write_text") as write, \
                patch.object(pathlib.Path, "glob", return_value=list(files)), \
                patch.object(source_worker.os, "chdir"), \
                patch.object(source_worker, "validate_video", return_value=valid, side_effect=validation_failure), \
                patch.object(source_worker, "BoundedYoutubeDL") as downloader:
            tool = downloader.return_value.__enter__.return_value
            tool.extract_info.return_value = {"id": "download-fixture"}
            tool.process_ie_result.return_value = info
            tool.process_ie_result.side_effect = failure
            source_worker.main()
        return json.loads(write.call_args.args[0])

    def test_missing_final_file_after_metadata_keeps_download_failure_reason(self):
        result = self.download()
        self.assertFalse(result["ok"])
        self.assertEqual(result.get("reason"), "MEDIA_DOWNLOAD_FAILED")
        self.assertEqual(result["failureType"], "ValueError")

    def test_exception_during_final_validation_keeps_download_failure_reason(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "video.mp4"
            path.write_bytes(b"tiny fixture")
            result = self.download(files=[path], validation_failure=RuntimeError("controlled validation failure"))
        self.assertFalse(result["ok"])
        self.assertEqual(result.get("reason"), "MEDIA_DOWNLOAD_FAILED")
        self.assertNotIn("controlled validation failure", json.dumps(result))

    def test_selected_known_size_over_limit_is_classified_without_a_final_file(self):
        for info in ({"id": "download-fixture", "filesize": 2147483649},
                     {"id": "download-fixture", "requested_downloads": [{"filesize": 2147483649}]},
                     {"id": "download-fixture", "requested_formats": [{"filesize": 2147483649}]}):
            with self.subTest(info=info):
                result = self.download(info)
                self.assertFalse(result["ok"])
                self.assertEqual(result.get("reason"), "MEDIA_TOO_LARGE")

    def test_unselected_or_estimated_sizes_do_not_turn_unknown_failure_into_size_rejection(self):
        for info in ({"id": "download-fixture", "formats": [{"filesize": 2147483649}]},
                     {"id": "download-fixture", "filesize_approx": 2147483649},
                     {"id": "download-fixture", "filesize": "2147483649"}):
            with self.subTest(info=info):
                self.assertEqual(self.download(info).get("reason"), "MEDIA_DOWNLOAD_FAILED")

    def test_exact_selected_limit_can_still_publish_a_valid_final_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "video.mp4"
            path.write_bytes(b"tiny fixture")
            result = self.download({"id": "download-fixture", "filesize": 2147483648}, files=[path])
        self.assertTrue(result["ok"], result)
        self.assertEqual(result["file"], "video.mp4")

    def test_actual_final_file_size_over_limit_has_a_size_reason(self):
        path = Mock(spec=pathlib.Path)
        path.suffix = ".mp4"
        path.name = "video.mp4"
        path.is_file.return_value = True
        path.is_symlink.return_value = False
        path.stat.return_value.st_size = 2147483649
        result = self.download(files=[path])
        self.assertFalse(result["ok"])
        self.assertEqual(result.get("reason"), "MEDIA_TOO_LARGE")

    def test_explicitly_unsupported_video_keeps_existing_format_reason(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "video.mp4"
            path.write_bytes(b"tiny fixture")
            result = self.download(files=[path], valid=False)
        self.assertFalse(result["ok"])
        self.assertEqual(result["reason"], "UNSUPPORTED_MEDIA_FORMAT")

    def test_explicit_file_size_errno_is_distinct_from_other_download_errors(self):
        too_large = OSError(errno.EFBIG, "controlled file size limit")
        wrapped = source_worker.yt_dlp.utils.DownloadError("controlled wrapper", exc_info=(OSError, too_large, None))
        for failure in (too_large, wrapped):
            with self.subTest(failure=type(failure).__name__):
                self.assertEqual(self.download(failure=failure).get("reason"), "MEDIA_TOO_LARGE")
        for failure in (OSError(errno.ENOSPC, "controlled disk capacity"),
                        RuntimeError("File is larger than max-filesize")):
            with self.subTest(failure=type(failure).__name__):
                self.assertEqual(self.download(failure=failure).get("reason"), "MEDIA_DOWNLOAD_FAILED")


class SourceRangeDownloadTest(unittest.TestCase):
    def test_native_downloader_uses_range_and_preserves_actual_video_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = pathlib.Path(directory) / "fixture.mp4"
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=16x16:d=0.2",
                            "-y", str(fixture)], check=True, timeout=10, capture_output=True)
            content = fixture.read_bytes()
            observed = []

            class RangeOnlyVideo(http.server.BaseHTTPRequestHandler):
                def log_message(self, *args):
                    pass

                def do_GET(self):
                    header = self.headers.get("Range")
                    observed.append(header)
                    if not header:
                        self.send_error(567)
                        return
                    start, end = header.removeprefix("bytes=").split("-", 1)
                    start = int(start)
                    end = min(int(end) if end else len(content) - 1, len(content) - 1)
                    body = content[start:end + 1]
                    self.send_response(206)
                    self.send_header("Content-Type", "video/mp4")
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Content-Range", f"bytes {start}-{end}/{len(content)}")
                    self.end_headers()
                    self.wfile.write(body)

            server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), RangeOnlyVideo)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            previous_directory = pathlib.Path.cwd()
            try:
                url = f"http://127.0.0.1:{server.server_port}/video.mp4"
                request = {"mode": "download", "httpSeconds": 3, "finalMaxBytes": 2147483648,
                           "metadataMaxBytes": 1048576, "url": url, "deadline": (time.time() + 20) * 1000}
                pathlib.Path("/work/request.json").write_text(json.dumps(request), encoding="utf-8")
                info = {"id": "range-fixture", "title": "Range fixture", "webpage_url": url,
                        "formats": [{"format_id": "http", "url": url, "ext": "mp4",
                                     "vcodec": "avc1", "acodec": "none", "height": 16}]}
                with patch.object(source_worker.BoundedYoutubeDL, "extract_info", return_value=info):
                    source_worker.main()
                result = json.loads(pathlib.Path("/work/worker-result.json").read_text(encoding="utf-8"))
                self.assertTrue(result["ok"], result)
                self.assertTrue(observed)
                self.assertTrue(all(header and header.startswith("bytes=") for header in observed))
                self.assertEqual(pathlib.Path("/work/video.mp4").read_bytes(), content)
            finally:
                os.chdir(previous_directory)
                server.shutdown()
                server.server_close()
                thread.join(timeout=5)


if __name__ == "__main__":
    unittest.main()
