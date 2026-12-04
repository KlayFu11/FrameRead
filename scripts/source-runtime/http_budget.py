import json
import os
import pathlib
import threading

import yt_dlp
from yt_dlp.networking.common import Response
from yt_dlp.networking.exceptions import HTTPError


class HttpBudget:
    def __init__(self, seconds):
        self.finished = False
        self.lock = threading.Lock()
        self.timer = threading.Timer(seconds, self.expire)
        self.timer.daemon = True
        self.timer.start()

    def expire(self):
        with self.lock:
            if self.finished:
                return
            # socket 的空闲超时不能约束慢速响应。结束本次工具，父入口随后回收整个进程树。
            try:
                pathlib.Path("worker-result.json").write_text(json.dumps({"ok": False, "reason": "SOURCE_TIMEOUT"}), encoding="utf-8")
            finally:
                os._exit(124)

    def finish(self):
        with self.lock:
            self.finished = True
            self.timer.cancel()


class DeadlineResponse(Response):
    def __init__(self, original, budget):
        super().__init__(original, original.url, original.headers, original.status, original.reason, original.extensions)
        self.budget = budget

    def read(self, amt=None):
        try:
            data = super().read(amt)
            if amt is None or (amt is not None and amt < 0) or (not data and amt != 0):
                self.budget.finish()
            return data
        except BaseException:
            self.budget.finish()
            raise

    def close(self):
        self.budget.finish()
        return super().close()


class BoundedYoutubeDL(yt_dlp.YoutubeDL):
    def __init__(self, *args, http_seconds, **kwargs):
        super().__init__(*args, **kwargs)
        self.http_seconds = http_seconds

    def urlopen(self, req):
        budget = HttpBudget(self.http_seconds)
        try:
            return DeadlineResponse(super().urlopen(req), budget)
        except HTTPError as error:
            error.response = DeadlineResponse(error.response, budget)
            raise
        except BaseException:
            budget.finish()
            raise
