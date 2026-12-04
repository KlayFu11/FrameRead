# 目的：只替换平台提取器，实际 worker、容器边界和成员校验仍参与运行测试。
import source_worker_impl as source_worker


class FixtureDownloader:
    def __init__(self, options, **kwargs):
        if options["writesubtitles"] or options["writeautomaticsub"]:
            raise AssertionError("enumeration must not download originals")

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def extract_info(self, url, download):
        if download:
            raise AssertionError("enumeration must not download video")
        return {"id": "abcdefghijk", "subtitles": {"en": [
            {"ext": "vtt", "url": "https://captions.example.com/one?sig=fixture"}]}}


source_worker.BoundedYoutubeDL = FixtureDownloader
source_worker.main()
