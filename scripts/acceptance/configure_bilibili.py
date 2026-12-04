import argparse
import os
import shutil
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description="Configure an explicitly supplied local Bilibili Cookie file for S12")
    parser.add_argument("cookie_file", type=Path)
    args = parser.parse_args()
    root = Path.cwd()
    if os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12" or root != Path("/root/frameread-s12"):
        parser.error("Run from /root/frameread-s12 inside FrameRead-S12")
    source = args.cookie_file
    if source.is_symlink() or not source.is_file() or not 9 < source.stat().st_size <= 16384:
        parser.error("Supply a regular, populated Cookie file of at most 16 KiB")
    # 只复制用户明确提供的私有文件，不从浏览器读取登录态，也不输出文件内容。
    directory = root / "secrets"
    directory.mkdir(mode=0o700, exist_ok=True)
    if directory.is_symlink():
        parser.error("Private directory must not be a symbolic link")
    directory.chmod(0o700)
    target = directory / "bilibili-cookie.txt"
    if target.is_symlink():
        parser.error("Private target must not be a symbolic link")
    os.umask(0o077)
    shutil.copyfile(source, target)
    target.chmod(0o600)
    env_file = root / ".env"
    lines = env_file.read_text(encoding="utf-8").splitlines()
    lines = [line for line in lines if not line.startswith("BILIBILI_COOKIE_FILE=")]
    lines.append(f"BILIBILI_COOKIE_FILE={target}")
    env_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
    env_file.chmod(0o600)
    print("Local Bilibili file configured; restart the S12 application before verification")


if __name__ == "__main__":
    main()
