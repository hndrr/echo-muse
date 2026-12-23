"""Android の ADB reverse を VM の HTTP プロキシだけに中継する。"""
import asyncio
import os
import sys
from urllib.parse import urlsplit
from urllib.request import getproxies


async def copy(reader, writer):
    while data := await reader.read(65536):
        writer.write(data)
        await writer.drain()


async def relay(reader, writer):
    upstream = None
    tasks = []
    try:
        remote, upstream = await asyncio.wait_for(
            asyncio.open_connection(proxy.hostname, proxy.port or 80), timeout=10
        )
        tasks = [asyncio.create_task(copy(reader, upstream)),
                 asyncio.create_task(copy(remote, writer))]
        await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
    except OSError as exc:
        print('上流プロキシ接続失敗:', type(exc).__name__, file=sys.stderr)
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        writer.close()
        if upstream:
            upstream.close()


async def main():
    async with await asyncio.start_unix_server(relay, "proxy.sock") as server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        proxy = urlsplit(getproxies().get("https", ""))
        if (proxy.scheme != "http" or not proxy.hostname or proxy.port == 0
                or proxy.username is not None):
            raise ValueError
    except ValueError:
        raise SystemExit("認証不要の HTTP プロキシを HTTPS_PROXY に指定してください") from None
    os.umask(0o077)
    asyncio.run(main())
