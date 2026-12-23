"""仮想端末から外への HTTPS 接続を中継する CONNECT プロキシ。

    gateway.py 作業先 {アドレス:ポート | Unix ソケットのパス} [--direct]

HTTPS_PROXY のプロキシへつなぐ。プロキシが未設定なら、--direct のときだけ直接つなぎ、
それ以外は起動しない。指定が不正なときも、直接接続に切り替えずに止まる。
直接つなぐ先は公開アドレスに限り、このホストや内部ネットワークには届かせない。
天気予報 API だけは、クラウドの共有 IP が
1日の利用上限に達していることが多いため、既定ではサンプルを返す。応答は
作業先の weather の内容 (sample / live / error) で接続ごとに切り替わる。
"""
import asyncio
import base64
import ipaddress
import json
import os
import socket
import ssl
import sys
from datetime import datetime, timedelta, timezone
from urllib.parse import unquote, urlsplit

WORK, LISTEN = sys.argv[1:3]
DIRECT = sys.argv[3:] == ["--direct"]
FORECAST_HOST = "api.open-meteo.com"


def upstream():
    # getproxies() は https_proxy が空だと HTTPS_PROXY まで無視するので、使わない
    url = os.environ.get("https_proxy") or os.environ.get("HTTPS_PROXY")
    if not url:
        if DIRECT:
            return None
        sys.exit("HTTPS_PROXY にプロキシを指定してください")
    try:
        proxy = urlsplit(url)
        valid = proxy.scheme in ("http", "https") and proxy.hostname and proxy.port != 0
    except ValueError:
        valid = False
    if not valid:
        # 認証情報を含むことがあるので、値は表示しない
        sys.exit("HTTPS_PROXY の形式が不正です。http://ホスト:ポート の形で指定してください")
    return proxy


UPSTREAM = upstream()
TLS = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
TLS.load_cert_chain(f"{WORK}/forecast.crt", f"{WORK}/forecast.key")


def weather_mode():
    try:
        with open(f"{WORK}/weather") as f:
            return f.read().strip()
    except FileNotFoundError:
        return "sample"


def sample_forecast():
    now = datetime.now(timezone(timedelta(hours=9)))
    return {
        "current": {
            "time": now.replace(minute=now.minute // 15 * 15).strftime("%Y-%m-%dT%H:%M"),
            "temperature_2m": 8.4, "weather_code": 2, "is_day": int(6 <= now.hour < 18),
        },
        "daily": {
            "time": [str(now.date() + timedelta(days=n)) for n in range(5)],
            "weather_code": [2, 61, 71, 95, 0],
            "temperature_2m_max": [12.3, 9.1, 2.4, 15.8, 11.0],
            "temperature_2m_min": [3.2, 4.6, -3.1, 7.7, -0.6],
            "precipitation_probability_max": [10, 90, 70, 60, 0],
        },
    }


def connect(*args, **kwargs):
    return asyncio.wait_for(asyncio.open_connection(*args, **kwargs), 10)


async def connect_upstream(head):
    secure = UPSTREAM.scheme == "https"
    reader, writer = await connect(
        UPSTREAM.hostname, UPSTREAM.port or (443 if secure else 80),
        ssl=ssl.create_default_context() if secure else None)
    if UPSTREAM.username is not None:
        login = f"{unquote(UPSTREAM.username)}:{unquote(UPSTREAM.password or '')}"
        head = head[:-2] + b"Proxy-Authorization: Basic %s\r\n\r\n" % base64.b64encode(login.encode())
    writer.write(head)
    return reader, writer


async def public_addresses(host, port):
    found = await asyncio.wait_for(
        asyncio.get_running_loop().getaddrinfo(host, port, type=socket.SOCK_STREAM), 10)
    return [info[4][0] for info in found if ipaddress.ip_address(info[4][0]).is_global]


async def connect_direct(addresses, port):
    # 確認したあとで別のアドレスに変わらないよう、名前ではなくアドレスでつなぐ
    for n, address in enumerate(addresses, 1):
        try:
            return await connect(address, port)
        except (OSError, asyncio.TimeoutError):
            if n == len(addresses):
                raise


async def copy(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
    except OSError:
        pass
    finally:
        writer.close()


async def reply(writer, status, body=b""):
    writer.write(b"HTTP/1.1 %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\n"
                 b"Connection: close\r\n\r\n%s" % (status, len(body), body))
    await writer.drain()
    writer.close()


async def serve_forecast(reader, writer, mode):
    writer.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
    await writer.drain()
    await writer.start_tls(TLS)
    await reader.readuntil(b"\r\n\r\n")
    if mode == "error":
        await reply(writer, b"503 Service Unavailable")
    else:
        await reply(writer, b"200 OK", json.dumps(sample_forecast()).encode())


async def handle(reader, writer):
    try:
        head = await reader.readuntil(b"\r\n\r\n")
        method, target, _ = head.split(b"\r\n", 1)[0].decode().split(" ")
        if method != "CONNECT":
            # 平文の HTTP は、プロキシがあればそのまま渡す
            if not UPSTREAM:
                return await reply(writer, b"403 Forbidden")
            up_reader, up_writer = await connect_upstream(head)
            return await asyncio.gather(copy(reader, up_writer), copy(up_reader, writer))
        host, _, port = target.rpartition(":")
        if host.endswith(".invalid"):
            return await reply(writer, b"403 Forbidden")
        mode = weather_mode()
        print(host, mode if host == FORECAST_HOST else "", flush=True)
        if host == FORECAST_HOST and mode != "live":
            return await serve_forecast(reader, writer, mode)
        if UPSTREAM:
            up_reader, up_writer = await connect_upstream(head)
        else:
            addresses = await public_addresses(host, int(port))
            if not addresses:
                print("refused:", host, flush=True)
                return await reply(writer, b"403 Forbidden")
            up_reader, up_writer = await connect_direct(addresses, int(port))
            writer.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
        await asyncio.gather(copy(reader, up_writer), copy(up_reader, writer))
    except (OSError, asyncio.TimeoutError, ValueError, asyncio.IncompleteReadError, asyncio.LimitOverrunError) as e:
        print("failed:", e, flush=True)
        writer.close()


async def main():
    if LISTEN.startswith("/"):
        start = asyncio.start_unix_server(handle, LISTEN)
    else:
        address, port = LISTEN.rsplit(":", 1)
        start = asyncio.start_server(handle, address, int(port))
    async with await start as server:
        print("ready", flush=True)
        await server.serve_forever()


asyncio.run(main())
