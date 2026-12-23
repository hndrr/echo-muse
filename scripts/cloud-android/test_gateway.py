"""gateway.py が、プロキシの設定に反した直接接続や、内部への直接接続をしないことを確かめる。

    python3 scripts/cloud-android/test_gateway.py
"""
import os
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

GATEWAY = Path(__file__).with_name("gateway.py")
# 外に出ずに試すため、名前の解決と公開アドレスへの接続だけを差し替えて gateway.py を動かす
FAKE_NETWORK = """
import asyncio, runpy, socket, sys
port, sys.argv = int(sys.argv[1]), sys.argv[2:]
names = {"public.test": ["8.8.8.8"], "internal.test": ["10.0.0.1", "127.0.0.1"], "mixed.test": ["127.0.0.1", "8.8.8.8"]}
resolve, connect = socket.getaddrinfo, asyncio.open_connection
def getaddrinfo(host, *args, **kwargs):
    return [info for name in names.get(host, [host]) for info in resolve(name, *args, **kwargs)]
def open_connection(host, *args, **kwargs):
    return connect("127.0.0.1", port) if host == "8.8.8.8" else connect(host, *args, **kwargs)
socket.getaddrinfo, asyncio.open_connection = getaddrinfo, open_connection
runpy.run_path(sys.argv[0], run_name="__main__")
"""
ESTABLISHED = b"HTTP/1.1 200 Connection established\r\n\r\n"


class GatewayTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.work = work.name
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=test",
                        "-keyout", f"{self.work}/forecast.key", "-out", f"{self.work}/forecast.crt"],
                       check=True, capture_output=True)
        self.proxy = self.serve(b"proxy")
        self.target = self.serve(b"target")

    def serve(self, greeting):
        server = socket.create_server(("127.0.0.1", 0))
        self.addCleanup(server.close)

        def accept():
            while True:
                try:
                    client, _ = server.accept()
                except OSError:
                    return
                with client:
                    client.sendall(greeting)

        threading.Thread(target=accept, daemon=True).start()
        return "127.0.0.1:%d" % server.getsockname()[1]

    def start(self, *options, **proxies):
        env = {k: v for k, v in os.environ.items() if k.lower() != "https_proxy"}
        process = subprocess.Popen([sys.executable, "-I", "-c", FAKE_NETWORK, self.target.split(":")[1],
                                    GATEWAY, self.work, f"{self.work}/sock", *options],
                                   env=env | proxies, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        self.addCleanup(process.stdout.close)
        self.addCleanup(process.wait)
        self.addCleanup(process.kill)
        return process.stdout.readline() == "ready\n"

    def route(self, *options, **proxies):
        self.assertTrue(self.start(*options, **proxies))
        return self.connect("public.test:443")

    def connect(self, target):
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(5)
            client.connect(f"{self.work}/sock")
            client.sendall(f"CONNECT {target} HTTP/1.1\r\n\r\n".encode())
            answer = b""
            while data := client.recv(100):
                answer += data
            return answer

    def test_empty_lowercase_variable_does_not_hide_the_proxy(self):
        self.assertEqual(b"proxy", self.route("--direct", HTTPS_PROXY=f"http://{self.proxy}", https_proxy=""))

    def test_lowercase_variable_alone_is_used(self):
        self.assertEqual(b"proxy", self.route("--direct", https_proxy=f"http://{self.proxy}"))

    def test_direct_connection_needs_the_option(self):
        self.assertFalse(self.start())
        self.assertEqual(ESTABLISHED + b"target", self.route("--direct"))

    def test_direct_connection_reaches_only_public_addresses(self):
        self.assertTrue(self.start("--direct"))
        self.assertEqual(ESTABLISHED + b"target", self.connect("mixed.test:443"))
        port = self.target.split(":")[1]
        for host in ("127.0.0.1", "localhost", "internal.test", "::1", "::ffff:127.0.0.1", "169.254.169.254", "192.168.0.1"):
            with self.subTest(host):
                self.assertTrue(self.connect(f"{host}:{port}").startswith(b"HTTP/1.1 403 "))

    def test_invalid_proxy_stops_the_gateway(self):
        for url in ("proxy.example:8080", "http://", "http://h:99999", "http://h:0", "socks5://h:1", "http://[bad"):
            with self.subTest(url):
                self.assertFalse(self.start("--direct", HTTPS_PROXY=url))


if __name__ == "__main__":
    unittest.main()
