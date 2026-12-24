#!/usr/bin/env python3
"""End-to-end test of the relay with the Linux kernel's own TCP/IP stack as the app side.

Needs root and pyroute2. Usage: tun_test.py CLASSPATH [LOSS_PERCENT]

The clients run in a separate network namespace whose only way out is a TUN interface, exactly
like apps behind an Android VPN. The servers run outside it.
"""
import ctypes
import fcntl
import hashlib
import os
import select
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time

from pyroute2 import IPRoute

SRV4, SRV6, DNS = "198.18.0.1", "fd00:77::1", "198.18.0.53"
CLONE_NEWNET = 0x40000000
RESULTS = []
HAS_V6 = os.path.exists("/proc/net/if_inet6")


def recv_all(s):
    h, n = hashlib.sha256(), 0
    while True:
        d = s.recv(65536)
        if not d:
            return h.hexdigest(), n
        h.update(d)
        n += len(d)


# ---------- servers (normal network) ----------
def serve(family, addr, port, handler):
    s = socket.socket(family, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind((addr, port))
    s.listen(512)

    def loop():
        while True:
            c, _ = s.accept()
            threading.Thread(target=run, args=(c,), daemon=True).start()

    def run(c):
        try:
            handler(c)
        except OSError:
            pass
        finally:
            c.close()

    threading.Thread(target=loop, daemon=True).start()


def h_echo(c):
    while d := c.recv(65536):
        c.sendall(d)


def h_download(c):
    n = int(c.makefile("rb").readline())
    data = os.urandom(1 << 20)
    h, left = hashlib.sha256(), n
    while left:
        d = data[: min(left, len(data))]
        c.sendall(d)
        h.update(d)
        left -= len(d)
    c.sendall(h.hexdigest().encode())


def h_upload(c):  # answers only after the client half-closes
    digest, n = recv_all(c)
    c.sendall(f"{digest} {n}".encode())


def h_reset(c):
    c.recv(10)
    c.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))


def h_slow_reader(c):
    time.sleep(1.5)
    h_upload(c)


def udp_server(family, addr, port, reply):
    s = socket.socket(family, socket.SOCK_DGRAM)
    s.bind((addr, port))

    def loop():
        while True:
            d, a = s.recvfrom(65535)
            s.sendto(reply(d), a)

    threading.Thread(target=loop, daemon=True).start()


def dns_reply(q):
    return q[:2] + b"\x81\x80\x00\x01\x00\x01\x00\x00\x00\x00" + q[12:] + \
        b"\xc0\x0c\x00\x01\x00\x01\x00\x00\x00\x3c\x00\x04" + socket.inet_aton(SRV4)


# ---------- clients (inside the namespace) ----------
def client(port, family=socket.AF_INET, timeout=20):
    s = socket.socket(family, socket.SOCK_STREAM)
    s.settimeout(timeout)
    s.connect((SRV6 if family == socket.AF_INET6 else SRV4, port))
    return s


def t_dns():
    q = b"\x12\x34\x01\x00\x00\x01\x00\x00\x00\x00\x00\x00\x03spy\x07example\x03com\x00\x00\x01\x00\x01"
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(1)
    s.connect(("10.111.222.2", 53))  # connected: replies must come from this exact address
    for _ in range(8):
        s.send(q)
        try:
            assert s.recv(512)[-4:] == socket.inet_aton(SRV4)
            return
        except socket.timeout:
            pass
    raise AssertionError("no DNS answer")


def t_echo(family=socket.AF_INET, msg=b"hello"):
    s = client(7001, family)
    for i in range(20):
        s.sendall(msg + bytes([i]))
        got = b""
        while len(got) < len(msg) + 1:
            got += s.recv(100)
        assert got == msg + bytes([i])
    s.close()


def t_download(size, family=socket.AF_INET, slow=False):
    s = client(7002, family)
    if slow:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
    s.sendall(b"%d\n" % size)
    if slow:
        time.sleep(1.5)  # lets the window close completely
    buf = bytearray()
    while d := s.recv(65536):
        buf += d
    assert len(buf) == size + 64, (len(buf), size + 64)
    assert hashlib.sha256(buf[:size]).hexdigest().encode() == bytes(buf[size:])


def t_upload(size, port=7003, family=socket.AF_INET):
    s = client(port, family)
    data = os.urandom(size)
    s.sendall(data)
    s.shutdown(socket.SHUT_WR)
    out = b""
    while d := s.recv(1000):
        out += d
    assert out.decode() == f"{hashlib.sha256(data).hexdigest()} {size}", out


def t_refused(port):
    t = time.time()
    try:
        client(port)
    except ConnectionRefusedError:
        assert time.time() - t < 5
        return
    raise AssertionError("connected")


def t_remote_reset():
    s = client(7004)
    s.sendall(b"x")
    try:
        assert s.recv(10) == b"", "data?"
    except ConnectionResetError:
        return
    raise AssertionError("clean close instead of reset")


def t_many(n):
    errs = []

    def one(i):
        try:
            t_download(20000 + i * 137) if i % 2 else t_upload(20000 + i * 137)
        except Exception as e:
            errs.append(repr(e))

    ts = [threading.Thread(target=one, args=(i,)) for i in range(n)]
    [t.start() for t in ts]
    [t.join() for t in ts]
    assert not errs, (len(errs), errs[:3])


def t_udp(family, addr, sizes):
    s = socket.socket(family, socket.SOCK_DGRAM)
    s.settimeout(1)
    for n in sizes:
        d = os.urandom(n)
        for _ in range(8):
            s.sendto(d, (addr, 7005))
            try:
                got, frm = s.recvfrom(65535)
                assert got == d and frm[0] == addr
                break
            except socket.timeout:
                pass
        else:
            raise AssertionError(f"no reply for {n}")


def t_udp_big_reply():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(1)
    for _ in range(12):
        s.sendto(b"big", (SRV4, 7006))
        try:
            assert s.recv(65535) == b"z" * 5000
            return
        except socket.timeout:
            pass
    raise AssertionError("no reply")


def t_tls_name():
    name = b"api.secret-host.example"
    sni = struct.pack("!HHHBH", 0, len(name) + 5, len(name) + 3, 0, len(name)) + name
    pad = struct.pack("!HH", 21, 1800) + bytes(1800)  # pushes the name into the second packet
    ext = pad + sni
    hello = b"\x03\x03" + bytes(32) + b"\x00" + b"\x00\x02\x13\x01" + b"\x01\x00" + struct.pack("!H", len(ext)) + ext
    hs = b"\x01" + len(hello).to_bytes(3, "big") + hello
    rec = b"\x16\x03\x01" + struct.pack("!H", len(hs)) + hs
    s = client(7001)
    s.sendall(rec)
    got = b""
    while len(got) < len(rec):
        got += s.recv(65536)
    assert got == rec


def run(name, fn, *a):
    t = time.time()
    try:
        fn(*a)
        ok, why = True, ""
    except Exception as e:
        ok, why = False, repr(e)
    dt = time.time() - t
    RESULTS.append(ok)
    print(f"{'PASS' if ok else 'FAIL'}  {name:34s} {dt:6.2f}s {why}", flush=True)
    return dt


def client_side(loss):
    v4, v6 = socket.AF_INET, socket.AF_INET6
    big = 1_000_000 if loss else 60_000_000
    mid = 300_000 if loss else 3_000_000
    run("dns through virtual address", t_dns)
    run("echo ipv4", t_echo)
    if HAS_V6:
        run("echo ipv6", t_echo, v6)
        run("download ipv6", t_download, 3_000_000, v6)
        run("upload ipv6", t_upload, 3_000_000, 7003, v6)
        run("udp ipv6", t_udp, v6, SRV6, [1, 100, 1400])
    else:
        print("SKIP  ipv6 (this kernel has none)")
    run("tls name split over packets", t_tls_name)
    dt = run(f"download {big // 1_000_000} MB", t_download, big)
    print(f"      = {big * 8 / dt / 1e6:.0f} Mbit/s")
    dt = run(f"upload {big // 1_000_000} MB", t_upload, big)
    print(f"      = {big * 8 / dt / 1e6:.0f} Mbit/s")
    run("slow app reader (window closes)", t_download, mid, v4, True)
    run("slow server reader", t_upload, mid, 7007)
    run("closed port is refused", t_refused, 7999)
    run("blocked app is refused", t_refused, 9099)
    if not loss:  # a lost reset cannot be told apart from a silent peer
        run("server reset reaches app", t_remote_reset)
    run("empty upload (immediate close)", t_upload, 0)
    n = 40 if loss else 150
    run(f"{n} parallel connections", t_many, n)
    run("udp ipv4", t_udp, v4, SRV4, [1, 100, 1400])
    run("udp reply larger than mtu", t_udp_big_reply)


def pump(tun, conn):
    f = conn.makefile("rb", 1 << 18)

    def down():
        while True:
            h = f.read(2)
            if len(h) < 2:
                return
            p = f.read(struct.unpack("!H", h)[0])
            try:
                os.write(tun, p)
            except OSError as e:
                print("tun write:", e, len(p))

    threading.Thread(target=down, daemon=True).start()
    while True:
        select.select([tun], [], [])
        p = os.read(tun, 65535)
        conn.sendall(struct.pack("!H", len(p)) + p)


def main():
    cp, loss = sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "0"
    ipr = IPRoute()
    lo = ipr.link_lookup(ifname="lo")[0]
    for a, p in [(SRV4, 32), (DNS, 32)] + ([(SRV6, 128)] if HAS_V6 else []):
        try:
            ipr.addr("add", index=lo, address=a, prefixlen=p)
        except Exception as e:
            if getattr(e, "code", 0) != 17:
                raise
    time.sleep(0.3)
    for fam, addr in [(socket.AF_INET, SRV4)] + ([(socket.AF_INET6, SRV6)] if HAS_V6 else []):
        for port, h in ((7001, h_echo), (7002, h_download), (7003, h_upload), (7004, h_reset), (7007, h_slow_reader)):
            serve(fam, addr, port, h)
        udp_server(fam, addr, 7005, lambda d: d)
        udp_server(fam, addr, 7006, lambda d: b"z" * 5000)
    udp_server(socket.AF_INET, DNS, 53, dns_reply)

    path = tempfile.mktemp(suffix=".sock")
    ls = socket.socket(socket.AF_UNIX)
    ls.bind(path)
    ls.listen(1)
    jvm = subprocess.Popen(["java", "-Xmx256m", "-cp", cp, "app.spycheck.core.net.HarnessKt", path, DNS, loss],
                           stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    conn, _ = ls.accept()
    assert jvm.stdout.readline().strip() == "READY"

    # Only this thread's network namespace changes; the server threads stay outside.

    def inside():
        if ctypes.CDLL(None, use_errno=True).unshare(CLONE_NEWNET) != 0:
            raise OSError(ctypes.get_errno(), "unshare")
        tun = os.open("/dev/net/tun", os.O_RDWR)
        fcntl.ioctl(tun, 0x400454CA, struct.pack("16sH22x", b"tun0", 0x1001))
        n = IPRoute()
        i = n.link_lookup(ifname="tun0")[0]
        n.link("set", index=n.link_lookup(ifname="lo")[0], state="up")
        n.link("set", index=i, mtu=1500, state="up")
        n.addr("add", index=i, address="10.111.222.1", prefixlen=30)
        n.route("add", dst="0.0.0.0/0", family=socket.AF_INET, gateway="10.111.222.2", oif=i)
        if HAS_V6:
            n.addr("add", index=i, address="fd00:99::1", prefixlen=126, flags=0x02)
            n.route("add", dst="::/0", oif=i, family=socket.AF_INET6)
        threading.Thread(target=pump, args=(tun, conn), daemon=True).start()
        client_side(float(loss))

    t = threading.Thread(target=inside)
    t.start()
    t.join()
    time.sleep(1)
    jvm.stdin.write("report\n")
    jvm.stdin.flush()
    lines = []
    while (line := jvm.stdout.readline().rstrip()) != "END" and line:
        lines.append(line)
    print("\n".join(lines))
    text = "\n".join(lines)
    for want, name in ((" spy.example.com ", "log shows the DNS name"),
                       (" api.secret-host.example ", "log shows the TLS name"),
                       ("ROW 666 ", "log shows the blocked app")):
        ok = want in text
        RESULTS.append(ok)
        print("PASS" if ok else "FAIL", "", name)
    ok = "BADSUM 0" in text and "ERROR" not in text
    RESULTS.append(ok)
    print("PASS" if ok else "FAIL", "", "no bad checksums or internal errors")
    jvm.kill()
    os.unlink(path)
    print(f"{sum(RESULTS)}/{len(RESULTS)} passed with {loss}% packet loss")
    os._exit(0 if all(RESULTS) else 1)


main()
