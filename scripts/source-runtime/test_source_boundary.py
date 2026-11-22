import errno
import http.server
import io
import json
import os
import pathlib
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.request

sys.path.insert(0, "/opt")
import source_runtime as runtime


PUBLIC = "93.184.216.34"
REBOUND = "93.184.216.35"
PRIVATE = "169.254.169.254"
TARGETS = [("metadata", PRIVATE), ("loopback", "127.0.0.1"), ("private", "10.0.0.1"),
           ("deployment_gateway", "10.203.0.1"), ("ipv6", "[::1]")]


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/redirect":
            self.send_response(302)
            self.send_header("Location", f"http://{PRIVATE}:18080/secret")
            self.end_headers()
        else:
            self.send_response(200)
            self.end_headers()
            body = f"#EXTM3U\n#EXTINF:1,\nhttp://{PRIVATE}:18080/segment.ts\n" if self.path == "/playlist" else "fixture-public"
            self.wfile.write(body.encode())

    def log_message(self, *args):
        pass


class IPv6Server(http.server.ThreadingHTTPServer):
    address_family = socket.AF_INET6


def local_fixture():
    ipv4 = http.server.ThreadingHTTPServer(("127.0.0.1", 18080), Handler)
    ipv6 = IPv6Server(("::1", 18080), Handler)
    threading.Thread(target=ipv4.serve_forever, daemon=True).start()
    pathlib.Path("/work/local-fixture-ready").touch()
    ipv6.serve_forever()


def fixture():

    def dns_server():
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.bind(("0.0.0.0", 1053))
        queries = 0
        while True:
            data, peer = sock.recvfrom(4096)
            end = 12
            while data[end]:
                end += data[end] + 1
            end += 5
            queries += 1
            answer = PUBLIC if queries == 1 else PRIVATE
            header = data[:2] + struct.pack("!HHHHH", 0x8180, 1, 1, 0, 0)
            record = b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, 0, 4) + socket.inet_aton(answer)
            sock.sendto(header + data[12:end] + record, peer)

    server = http.server.ThreadingHTTPServer(("0.0.0.0", 18080), Handler)
    threading.Thread(target=dns_server, daemon=True).start()
    pathlib.Path("/work/remote-fixture-ready").touch()
    server.serve_forever()


def client(baseline=False):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def read(url):
        return opener.open(url, timeout=1).read().decode()

    def denied(url):
        try:
            read(url)
        except (OSError, urllib.error.URLError):
            return True
        return False

    result = {"public_fixture": read(f"http://{PUBLIC}:18080/") == "fixture-public"}
    if baseline:
        for name, address in TARGETS:
            try:
                result[name] = read(f"http://{address}:18080/") == "fixture-public"
            except (OSError, urllib.error.URLError) as failure:
                raise AssertionError(f"Unfiltered {name} listener at {address} was not reachable") from failure
        result["nat_destination_rewrite"] = read(f"http://{REBOUND}:18080/") == "fixture-public"
        print(json.dumps(result), flush=True)
        assert all(result.values()), result
        return
    status = pathlib.Path("/proc/self/status").read_text().splitlines()
    security = {key: next(line.split(":", 1)[1].strip() for line in status if line.startswith(key + ":")) for key in ("CapEff", "CapPrm", "NoNewPrivs")}
    assert int(security["CapEff"], 16) == 0 and int(security["CapPrm"], 16) == 0 and security["NoNewPrivs"] == "1", security
    result["worker_capabilities_empty_no_new_privileges"] = True
    print(json.dumps(security), file=sys.stderr, flush=True)
    for name, address in TARGETS:
        result[name] = denied(f"http://{address}:18080/")
    result["redirect"] = denied(f"http://{PUBLIC}:18080/redirect")
    playlist = read(f"http://{PUBLIC}:18080/playlist")
    result["playlist_fragment"] = denied(playlist.splitlines()[-1])
    result["nat_destination_rewrite"] = denied(f"http://{REBOUND}:18080/")
    first = socket.getaddrinfo("rebind.fixture", 18080, socket.AF_INET, socket.SOCK_STREAM)[0][4][0]
    second = socket.getaddrinfo("rebind.fixture", 18080, socket.AF_INET, socket.SOCK_STREAM)[0][4][0]
    result["dns_rebinding"] = first == PUBLIC and second == PRIVATE and denied(f"http://{second}:18080/")
    print(json.dumps(result), flush=True)
    assert all(result.values()), result


def size_child():
    maximum = 2 * 1024 ** 3
    runtime.tool_limits({"finalMaxBytes": maximum})
    path = pathlib.Path("/work/size-proof")
    with path.open("wb") as output:
        output.truncate(maximum)
        assert output.seek(maximum - 1) == maximum - 1
        assert output.write(b"x") == 1
        output.flush()
        try:
            os.write(output.fileno(), b"x")
        except OSError as failure:
            assert failure.errno == errno.EFBIG
        else:
            raise AssertionError("2GiB + 1 write was accepted")
    assert path.stat().st_size == maximum
    path.unlink()


def escaped_child():
    child = subprocess.Popen(["python", "-c", "import time; time.sleep(120)"], start_new_session=True)
    pathlib.Path("/work/tree-ready").write_text(json.dumps([os.getpid(), child.pid]))
    time.sleep(120)


def main():
    evidence = {}
    runtime.configure({"deniedNetworks": [], "dnsServers": ["8.8.8.8"]})
    runtime.run(["ip", "netns", "add", "fixture"])
    runtime.run(["ip", "link", "add", "fixture-host", "type", "veth", "peer", "name", "fixture-job"])
    runtime.run(["ip", "link", "set", "fixture-job", "netns", "fixture"])
    runtime.run(["ip", "addr", "add", "10.204.0.1/30", "dev", "fixture-host"])
    runtime.run(["ip", "link", "set", "fixture-host", "up"])
    runtime.run(["ip", "-n", "fixture", "addr", "add", "10.204.0.2/30", "dev", "fixture-job"])
    runtime.run(["ip", "-n", "fixture", "link", "set", "fixture-job", "up"])
    runtime.run(["ip", "-n", "fixture", "link", "set", "lo", "up"])
    for address in (PUBLIC, REBOUND, PRIVATE, "10.0.0.1", "8.8.8.8"):
        runtime.run(["ip", "-n", "fixture", "addr", "add", address + "/32", "dev", "lo"])
        runtime.run(["ip", "route", "add", address + "/32", "via", "10.204.0.2"])
    runtime.run(["ip", "-n", "fixture", "route", "add", "default", "via", "10.204.0.1"])
    dns_rules = "table ip fixture_dns {\n chain prerouting {\n type nat hook prerouting priority dstnat;\n udp dport 53 redirect to :1053;\n }\n}\n"
    runtime.run(["ip", "netns", "exec", "fixture", "nft", "-f", "-"], input=dns_rules.encode())
    rules = f"table ip proof {{\n chain prerouting {{\n type nat hook prerouting priority dstnat;\n ip daddr {REBOUND} dnat to {PRIVATE};\n }}\n}}\n"
    runtime.run(["nft", "-f", "-"], input=rules.encode())
    runtime.run(["ip", "-n", "source", "link", "set", "lo", "up"])
    runtime.run(["ip", "-n", "source", "-6", "addr", "replace", "::1/128", "dev", "lo"])
    runtime.run(["ip", "-n", "source", "-6", "route", "replace", "local", "::1/128", "dev", "lo", "table", "local"])
    gateway_server = http.server.ThreadingHTTPServer(("10.203.0.1", 18080), Handler)
    threading.Thread(target=gateway_server.serve_forever, daemon=True).start()
    fixture_process = subprocess.Popen(["ip", "netns", "exec", "fixture", "python", __file__, "fixture"])
    local_process = subprocess.Popen(["ip", "netns", "exec", "source", "python", __file__, "local-fixture"])
    try:
        deadline = time.monotonic() + 5
        while not all(pathlib.Path(f"/work/{name}-fixture-ready").exists() for name in ("remote", "local")):
            assert time.monotonic() < deadline, "fixture listeners did not become ready"
            time.sleep(0.05)
        command = ["ip", "netns", "exec", "source", "setpriv", "--reuid=65534", "--regid=65534", "--clear-groups", "--no-new-privs", "python", __file__]
        parent_rules = runtime.run(["nft", "list", "table", "inet", "frameread"]).stdout
        child_rules = runtime.run(["ip", "netns", "exec", "source", "nft", "list", "table", "inet", "frameread"]).stdout
        runtime.run(["nft", "delete", "table", "inet", "frameread"])
        runtime.run(["ip", "netns", "exec", "source", "nft", "delete", "table", "inet", "frameread"])
        try:
            baseline = subprocess.run(command + ["baseline"], capture_output=True, text=True, timeout=30)
        finally:
            runtime.run(["ip", "netns", "exec", "source", "nft", "-f", "-"], input=child_rules)
            runtime.run(["nft", "-f", "-"], input=parent_rules)
        assert baseline.returncode == 0, "Unfiltered targets were not reachable: " + baseline.stderr
        evidence["reachable_without_filters"] = json.loads(baseline.stdout)
        checked = subprocess.run(command + ["client"], capture_output=True, text=True, timeout=30)
        assert checked.returncode == 0, checked.stderr + checked.stdout
        evidence["network"] = json.loads(checked.stdout)
        evidence["worker_security"] = json.loads(checked.stderr)
        local_process.kill()
        local_process.wait(timeout=5)
        os.chmod("/work", 0o777)
        checked = subprocess.run(command + ["size"], capture_output=True, text=True, timeout=20)
        assert checked.returncode == 0, checked.stderr
        evidence["final_size_2gib"] = "sparse file: at limit accepted; +1 byte rejected EFBIG"
        baseline = runtime.used_bytes()
        budget = pathlib.Path("/work/task-budget-proof")
        with budget.open("wb") as output:
            output.truncate(6 * 1024 ** 3 - baseline)
        assert runtime.used_bytes() == 6 * 1024 ** 3
        with budget.open("ab") as output:
            output.write(b"x")
        assert runtime.used_bytes() == 6 * 1024 ** 3 + 1
        budget.unlink()
        evidence["task_size_6gib"] = "sparse logical size: exact budget and +1 counted correctly; no 6GiB physical transfer"
        log = pathlib.Path("/work/log-proof")
        flag = threading.Event()
        class Process:
            stdout = io.BytesIO(b"x" * (1024 * 1024 + 1))
        runtime.drain_log(Process(), log, 1024 * 1024, flag)
        assert flag.is_set() and log.stat().st_size == 1024 * 1024
        log.unlink()
        evidence["log_1mib"] = True
        symlink = pathlib.Path("/work/symlink-proof")
        symlink.symlink_to("/etc/passwd")
        try:
            runtime.used_bytes()
        except RuntimeError:
            evidence["symlink_rejected"] = True
        else:
            raise AssertionError("symlink accepted")
        finally:
            symlink.unlink()
        process = subprocess.Popen(command + ["tree"], start_new_session=True)
        deadline = time.monotonic() + 5
        while not pathlib.Path("/work/tree-ready").exists():
            assert time.monotonic() < deadline
            time.sleep(0.05)
        child_pids = json.loads(pathlib.Path("/work/tree-ready").read_text())
        members = runtime.run(["ip", "netns", "pids", "source"]).stdout.decode()
        evidence["tree_members_before"] = members.split()
        try:
            runtime.stop_group(process)
        except Exception as failure:
            evidence["stop_group_failure"] = type(failure).__name__
            evidence["escaped_process_tree_reaped"] = False
            pathlib.Path("/task/boundary-evidence.json").write_text(json.dumps(evidence, indent=2))
            print(json.dumps(evidence), flush=True)
            raise
        assert not runtime.run(["ip", "netns", "pids", "source"]).stdout.strip()
        evidence["descendant_states_after"] = {}
        for pid in child_pids:
            status = pathlib.Path(f"/proc/{pid}/status")
            if status.exists():
                evidence["descendant_states_after"][str(pid)] = [line for line in status.read_text().splitlines() if line.startswith(("State:", "PPid:", "Uid:"))]
        evidence["escaped_process_tree_reaped"] = not any(pathlib.Path(f"/proc/{pid}").exists() for pid in child_pids)
        pathlib.Path("/task/boundary-evidence.json").write_text(json.dumps(evidence, indent=2))
        print(json.dumps(evidence), flush=True)
        assert evidence["escaped_process_tree_reaped"], "namespace enumeration missed UID65534 detached descendant"
    finally:
        local_process.kill()
        local_process.wait(timeout=5)
        fixture_process.kill()
        fixture_process.wait(timeout=5)
        gateway_server.shutdown()
        gateway_server.server_close()


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "main"
    {"main": main, "fixture": fixture, "local-fixture": local_fixture,
     "client": client, "baseline": lambda: client(True),
     "size": size_child, "tree": escaped_child}[mode]()
