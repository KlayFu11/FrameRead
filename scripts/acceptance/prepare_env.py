import argparse
import os
import re
import secrets
import shlex
from pathlib import Path


PROVIDER_KEYS = (
    "SILICONFLOW_API_KEY", "SILICONFLOW_BASE_URL", "LLM_API_KEY", "LLM_BASE_URL", "LLM_MODEL",
    "ASR_API_KEY", "ASR_URL", "ASR_MODEL", "EMBEDDING_API_KEY", "EMBEDDING_BASE_URL",
    "EMBEDDING_MODEL", "EMBEDDING_PROTOCOL",
)


def read_config(path):
    values = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.removeprefix("export ").partition("=")
        if not separator or not re.fullmatch(r"[A-Z][A-Z0-9_]*", key):
            raise ValueError("Expected plain environment assignments; no source file was executed")
        # Shell 赋值里的 # 可属于值；只有空白分隔的后续 token 才能开始注释。
        if value[:1].isspace() and value.lstrip().startswith("#"):
            value = ""
        lexer = shlex.shlex(value, posix=True)
        lexer.whitespace_split = True
        lexer.commenters = ""
        first = next(lexer, "")
        trailing = next(lexer, None)
        if trailing is not None and not trailing.startswith("#"):
            raise ValueError("Environment values containing spaces must be quoted")
        values[key] = first
    return values


def main():
    parser = argparse.ArgumentParser(description="Prepare a fresh S12 private environment without printing secrets")
    parser.add_argument("provider_config", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--denied-networks", required=True)
    args = parser.parse_args()
    if os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12":
        parser.error("Run only inside FrameRead-S12")
    values = read_config(Path(__file__).with_name("s12.env.example"))
    providers = read_config(args.provider_config)
    for key in PROVIDER_KEYS:
        values.pop(key, None)
    for key in PROVIDER_KEYS:
        if key in providers:
            values[key] = providers[key]
    for key in ["MYSQL_ROOT_PASSWORD", "DB_PASSWORD", "REDIS_PASSWORD", "MINIO_SECRET_KEY", "QDRANT_API_KEY"]:
        values[key] = secrets.token_urlsafe(30)
    values["SOURCE_DENIED_NETWORKS"] = args.denied_networks
    os.umask(0o077)
    with args.output.open("x", encoding="utf-8", newline="\n") as target:
        for key, value in values.items():
            target.write(key + "=" + shlex.quote(value) + "\n")
    print("Prepared fresh local environment; provider values were reused without displaying them")


if __name__ == "__main__":
    main()
