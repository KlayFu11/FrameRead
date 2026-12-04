import ipaddress
import json
import os
import pathlib
import resource
import signal
import stat
import subprocess
import sys
import threading
import time


SPECIAL = ["0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
           "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16",
           "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4"]
WORKER_UID = 65534


def run(arguments, **kwargs):
    return subprocess.run(arguments, check=True, timeout=10, capture_output=True, **kwargs)


def configure(request):
    if os.geteuid() != 0:
        raise RuntimeError("root setup required")
    denied = [ipaddress.ip_network(value, strict=False) for value in SPECIAL + request["deniedNetworks"]]
    dns = [ipaddress.ip_address(value) for value in request["dnsServers"]]
    if not dns or any(value.version != 4 or not value.is_global or any(value in network for network in denied if network.version == 4) for value in dns):
        raise ValueError("invalid approved DNS")
    routes = json.loads(run(["ip", "-j", "route", "show"]).stdout)
    denied.extend(ipaddress.ip_network(route["dst"], strict=False) for route in routes if route.get("dst") not in {None, "default"})
    denied.extend(ipaddress.ip_network(route["gateway"] + "/32") for route in routes if route.get("gateway"))
    blocked = ", ".join(str(value) for value in denied if value.version == 4)
    dns_set = ", ".join(str(value) for value in dns)
    run(["ip", "netns", "add", "source"])
    run(["ip", "link", "add", "source-host", "type", "veth", "peer", "name", "source-job"])
    run(["ip", "link", "set", "source-job", "netns", "source"])
    run(["ip", "address", "add", "10.203.0.1/30", "dev", "source-host"])
    run(["ip", "link", "set", "source-host", "up"])
    run(["ip", "-n", "source", "address", "add", "10.203.0.2/30", "dev", "source-job"])
    run(["ip", "-n", "source", "link", "set", "source-job", "up"])
    run(["ip", "-n", "source", "route", "add", "default", "via", "10.203.0.1"])
    # IPv6 在该参考入口完全关闭；不能借由映射、过渡或链路本地地址出网。
    run(["ip", "netns", "exec", "source", "ip", "-6", "route", "flush", "table", "all"])
    pathlib.Path("/etc/netns/source").mkdir(parents=True, exist_ok=True)
    pathlib.Path("/etc/netns/source/resolv.conf").write_text("".join(f"nameserver {value}\n" for value in dns) + "options timeout:2 attempts:1\n", encoding="utf-8")
    forward = pathlib.Path("/proc/sys/net/ipv4/ip_forward")
    if forward.read_text().strip() != "1":
        forward.write_text("1")
    parent_rules = f"""table inet frameread {{
 set blocked {{ type ipv4_addr; flags interval; auto-merge; elements = {{ {blocked} }} }}
 chain input {{ type filter hook input priority -150; policy accept; iifname \"source-host\" drop; }}
 chain forward {{ type filter hook forward priority -150; policy drop;
  meta nfproto ipv6 drop;
  iifname \"source-host\" ip daddr @blocked drop;
  iifname \"source-host\" ip saddr != 10.203.0.2 drop;
  iifname \"source-host\" ip daddr {{ {dns_set} }} udp dport 53 accept;
  iifname \"source-host\" ip daddr {{ {dns_set} }} tcp dport 53 accept;
  iifname \"source-host\" tcp dport != 53 accept;
  oifname \"source-host\" ct state established,related accept;
 }}
 chain postcheck {{ type filter hook postrouting priority 110; policy accept;
  oifname != \"source-host\" ip daddr @blocked drop;
 }}
}}
table ip frameread_nat {{
 chain postrouting {{ type nat hook postrouting priority srcnat; policy accept;
  ip saddr 10.203.0.2 oifname != \"source-host\" masquerade;
 }}
}}
"""
    child_rules = f"""table inet frameread {{
 set blocked {{ type ipv4_addr; flags interval; auto-merge; elements = {{ {blocked} }} }}
 chain input {{ type filter hook input priority -150; policy drop; ct state established,related accept; }}
 chain output {{ type filter hook output priority -150; policy drop;
  meta nfproto ipv6 drop;
  ip daddr @blocked drop;
  ip daddr {{ {dns_set} }} udp dport 53 accept;
  ip daddr {{ {dns_set} }} tcp dport 53 accept;
  tcp dport != 53 accept;
 }}
}}
"""
    run(["nft", "-f", "-"], input=parent_rules.encode())
    run(["ip", "netns", "exec", "source", "nft", "-f", "-"], input=child_rules.encode())
    # 实际检查规则已挂入子命名空间，不把配置文件存在当作隔离可用。
    rules = run(["ip", "netns", "exec", "source", "nft", "list", "table", "inet", "frameread"]).stdout
    if b"hook output" not in rules or b"policy drop" not in rules:
        raise RuntimeError("missing egress boundary")


def used_bytes():
    total = 0
    for base in (pathlib.Path("/work"), pathlib.Path("/task")):
        for path in base.rglob("*"):
            if path.is_symlink():
                raise RuntimeError("symlink in source directory")
            if path.is_file():
                total += path.stat().st_size
    return total


def chmod_preserving_owner(path, mode):
    owner = path.stat()
    if os.geteuid() == 0 and owner.st_uid != 0:
        os.chown(path, 0, 0)
        try:
            os.chmod(path, mode)
        finally:
            os.chown(path, owner.st_uid, owner.st_gid)
        return
    os.chmod(path, mode)


def allow_task_traversal(task=pathlib.Path("/task")):
    if task.is_symlink() or not task.is_dir():
        raise ValueError("invalid task directory")
    original_mode = task.stat().st_mode & 0o777
    # worker 只需要穿过任务根访问自己的 0700 scratch，任务根的 group/other 保持不可写。
    traversal_mode = (original_mode & 0o700) | 0o511
    if traversal_mode != original_mode:
        chmod_preserving_owner(task, traversal_mode)
    return original_mode


def restore_task_mode(task, original_mode):
    chmod_preserving_owner(task, original_mode)


def prepare_task_scratch(task=pathlib.Path("/task"), worker_uid=WORKER_UID):
    scratch = task / "work"
    if task.is_symlink() or not task.is_dir() or scratch.is_symlink():
        raise ValueError("invalid task directory")
    try:
        scratch.mkdir(mode=0o700)
    except FileExistsError:
        if not scratch.is_dir():
            raise ValueError("task scratch directory is not a directory")
        for child in scratch.iterdir():
            if child.is_symlink() or not child.is_file():
                raise ValueError("unexpected task scratch entry")
            child.unlink()
    chmod_preserving_owner(scratch, 0o700)
    os.chown(scratch, worker_uid, worker_uid)
    return scratch


def restore_task_scratch(scratch, owner_uid, owner_gid):
    if scratch.is_symlink() or not scratch.is_dir():
        raise ValueError("invalid task scratch directory")

    def restore(path):
        entry = path.lstat()
        if stat.S_ISLNK(entry.st_mode):
            os.chown(path, owner_uid, owner_gid, follow_symlinks=False)
            return
        if stat.S_ISDIR(entry.st_mode):
            with os.scandir(path) as children:
                for child in children:
                    restore(path / child.name)
            chmod_preserving_owner(path, 0o700)
            os.chown(path, owner_uid, owner_gid)
            return
        if not stat.S_ISREG(entry.st_mode):
            raise ValueError("unexpected task scratch entry")
        chmod_preserving_owner(path, 0o600)
        os.chown(path, owner_uid, owner_gid)

    restore(scratch)


def publish_download(scratch, filename, maximum, task_maximum, task=pathlib.Path("/task")):
    if filename not in {"video.mp4", "video.mov", "video.mkv", "video.avi", "video.webm", "video.m4v"}:
        raise ValueError("invalid final file")
    final = scratch / filename
    if final.is_symlink() or not final.is_file() or final.stat().st_size == 0:
        raise ValueError("missing final file")
    if final.stat().st_size > maximum:
        return {"ok": False, "reason": "MEDIA_TOO_LARGE"}
    # 合并时可能同时存在近 2 GiB 的输入和输出。先清理 scratch 中的中间分轨，
    # 再把最终文件同文件系统原子移动到任务根目录，避免复制峰值超过 6 GiB。
    for child in scratch.iterdir():
        if child == final:
            continue
        if child.is_symlink() or not child.is_file():
            raise ValueError("unexpected scratch entry")
        child.unlink()
    target = task / filename
    if target.is_symlink() or target.exists():
        raise ValueError("final task file already exists")
    owner = task.stat()
    if used_bytes() > task_maximum:
        raise ValueError("task budget")
    os.replace(final, target)
    chmod_preserving_owner(target, 0o600)
    os.chown(target, owner.st_uid, owner.st_gid)
    if target.is_symlink() or not target.is_file() or target.stat().st_size > maximum:
        raise ValueError("invalid published file")
    return {"ok": True, "file": filename}


def tool_limits(request):
    resource.setrlimit(resource.RLIMIT_FSIZE, (request["finalMaxBytes"], request["finalMaxBytes"]))
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    os.umask(0o077)


def stop_group(process):
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait(timeout=10)
    remaining = run(["ip", "netns", "pids", "source"]).stdout.decode().split()
    for pid in remaining:
        try:
            os.kill(int(pid), signal.SIGKILL)
        except ProcessLookupError:
            pass
    for _ in range(40):
        remaining = run(["ip", "netns", "pids", "source"]).stdout.strip()
        # PID 1 接管的下载器孙进程必须回收，僵尸进程不能误判为仍在运行。
        while True:
            try:
                pid, _ = os.waitpid(-1, os.WNOHANG)
                if pid == 0:
                    break
            except ChildProcessError:
                break
        # 先采样 namespace，再回收退出进程，避免采样期间退出的孙进程留为僵尸。
        if not remaining:
            return
        time.sleep(0.05)
    raise RuntimeError("source process tree not settled")


def drain_log(process, logfile, maximum, exceeded):
    with logfile.open("wb") as output:
        used = 0
        while True:
            block = process.stdout.read(4096)
            if not block:
                return
            remaining = maximum - used
            if len(block) > remaining:
                output.write(block[:max(0, remaining)])
                exceeded.set()
                return
            output.write(block)
            used += len(block)


def main():
    result = {"ok": False, "reason": "SOURCE_FETCH_UNAVAILABLE"}
    process = None
    phase = "request"
    task_mode = None
    task_owner = None
    scratch = None
    task = pathlib.Path("/task")
    try:
        request_path = pathlib.Path("/task/source-request.json")
        if request_path.stat().st_size > 65536:
            raise ValueError("request exceeded")
        request = json.loads(request_path.read_text(encoding="utf-8"))
        if request["mode"] not in {"inspect", "inspect-subtitles", "download", "probe"} or request["deadline"] <= time.time() * 1000:
            raise ValueError("invalid operation")
        phase = "network"
        configure(request)
        phase = "worker"
        os.chmod("/work", 0o777)
        task_stat = task.stat()
        task_owner = (task_stat.st_uid, task_stat.st_gid)
        task_mode = allow_task_traversal(task)
        scratch = prepare_task_scratch(task)
        request["scratchDirectory"] = str(scratch)
        work_request = pathlib.Path("/work/request.json")
        work_request.write_text(json.dumps(request), encoding="utf-8")
        os.chmod(work_request, 0o644)
        logfile = pathlib.Path("/work/tool.log")
        exceeded = threading.Event()
        process = subprocess.Popen(["ip", "netns", "exec", "source", "setpriv", "--reuid=65534", "--regid=65534", "--clear-groups", "--no-new-privs", "python", "/opt/source_worker.py"],
                                       stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                       env={"PATH": "/usr/local/bin:/usr/bin:/bin", "HOME": str(scratch),
                                            "TMPDIR": str(scratch), "LANG": "C.UTF-8"},
                                       start_new_session=True, preexec_fn=lambda: tool_limits(request))
        reader = threading.Thread(target=drain_log, args=(process, logfile, request["logMaxBytes"], exceeded), daemon=True)
        reader.start()
        violated = False
        while process.poll() is None:
            if time.time() * 1000 >= request["deadline"]:
                result["reason"] = "SOURCE_TIMEOUT"
                violated = True
                break
            if exceeded.is_set() or used_bytes() > request["taskMaxBytes"]:
                violated = True
                break
            time.sleep(0.1)
        stop_group(process)
        reader.join(timeout=5)
        if reader.is_alive() or exceeded.is_set():
            violated = True
        process = None
        output = pathlib.Path("/work/worker-result.json")
        if not violated and output.is_file() and not output.is_symlink() and output.stat().st_size <= request["metadataMaxBytes"]:
            result = json.loads(output.read_text(encoding="utf-8"))
        if result.get("ok") and request["mode"] == "download":
            filename = result.get("file", "")
            published = publish_download(scratch, filename, request["finalMaxBytes"], request["taskMaxBytes"])
            if published.get("ok"):
                # 文件交接只更新路径；来源元数据仍由生产 worker 提供给业务接入层。
                result.update(published)
            else:
                result = published
        result["boundary"] = "netns-nftables-v1"
    except Exception as failure:
        # 只保留固定阶段和异常类型，原异常可能包含带签名的来源材料。
        result = {"ok": False, "reason": "SOURCE_FETCH_UNAVAILABLE", "phase": phase, "failureType": type(failure).__name__}
    finally:
        if process is not None:
            try:
                stop_group(process)
                process = None
            except Exception:
                # Docker PID namespace 的停止确认仍由宿主执行器核对，失败不得发布成功结果。
                result = {"ok": False, "reason": "SOURCE_FETCH_UNAVAILABLE"}
        if process is None and scratch is not None and task_owner is not None:
            try:
                restore_task_scratch(scratch, *task_owner)
            except Exception:
                result = {"ok": False, "reason": "SOURCE_FETCH_UNAVAILABLE"}
        if process is None and task_mode is not None:
            try:
                restore_task_mode(task, task_mode)
            except Exception:
                result = {"ok": False, "reason": "SOURCE_FETCH_UNAVAILABLE"}
        pathlib.Path("/task/source-result.json").write_text(json.dumps(result, ensure_ascii=False, allow_nan=False), encoding="utf-8")
    return 0 if result.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
