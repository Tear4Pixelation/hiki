"""Test harness for real-browser RTC tests: serve one local Hiki server under extra loopback origins.

Each origin (e.g. http://127.0.0.1:18791, http://cleo.localhost:18791) gets its own cookies and browser storage, so
several browser tabs act as different people on different devices against the same server. Requests are forwarded
with Host and Origin rewritten to the server's canonical origin; the canonical origin in responses (Location, CSP,
bodies) is rewritten back to the proxy's origin. WebSockets are tunnelled frame by frame. Local testing only: it
weakens the server's Host and Origin checks for whoever can reach the proxy (it listens on 127.0.0.1).

Usage: python3 origin_proxy.py <canonical-origin> <listen-port> [<listen-port> ...]
See README.md next to this file for the whole procedure.
"""
import asyncio
import sys

import aiohttp
from aiohttp import web

HOP_HEADERS = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailers",
               "transfer-encoding", "upgrade", "content-length", "content-encoding", "host"}


def make_app(canonical: str) -> web.Application:
    canonical_host = canonical.split("://", 1)[1]

    async def handle(request: web.Request) -> web.StreamResponse:
        proxy_origin = f"{request.scheme}://{request.host}"
        target = canonical + str(request.rel_url)
        headers = {key: value for key, value in request.headers.items() if key.lower() not in HOP_HEADERS}
        headers["Host"] = canonical_host
        if "Origin" in headers:
            headers["Origin"] = canonical
        if "Referer" in headers:
            headers["Referer"] = headers["Referer"].replace(proxy_origin, canonical)
        session: aiohttp.ClientSession = request.app["session"]

        if request.headers.get("Upgrade", "").lower() == "websocket":
            client_socket = web.WebSocketResponse()
            socket_headers = {key: value for key, value in headers.items() if not key.lower().startswith("sec-websocket")}
            async with session.ws_connect(target.replace("http", "ws", 1), headers=socket_headers, max_msg_size=0) as server_socket:
                await client_socket.prepare(request)

                async def pump(source, sink):
                    async for message in source:
                        if message.type == aiohttp.WSMsgType.TEXT:
                            await sink.send_str(message.data)
                        elif message.type == aiohttp.WSMsgType.BINARY:
                            await sink.send_bytes(message.data)
                        else:
                            break
                    await sink.close()

                await asyncio.gather(pump(client_socket, server_socket), pump(server_socket, client_socket),
                                     return_exceptions=True)
            return client_socket

        body = await request.read()
        async with session.request(request.method, target, headers=headers, data=body or None,
                                   allow_redirects=False, auto_decompress=True) as upstream:
            payload = await upstream.read()
            response_headers = {}
            for key, value in upstream.headers.items():
                if key.lower() in HOP_HEADERS or key.lower() == "set-cookie":
                    continue
                if key.lower() in ("location", "content-security-policy", "access-control-allow-origin", "link"):
                    value = value.replace(canonical, proxy_origin)
                response_headers.setdefault(key, value)
            response = web.Response(status=upstream.status, headers=response_headers)
            for cookie in upstream.headers.getall("Set-Cookie", []):
                response.headers.add("Set-Cookie", cookie)
            content_type = upstream.headers.get("Content-Type", "")
            if any(kind in content_type for kind in ("text/", "json", "javascript")):
                payload = payload.replace(canonical.encode(), proxy_origin.encode())
            response.body = payload
            return response

    async def on_startup(app: web.Application) -> None:
        app["session"] = aiohttp.ClientSession(cookie_jar=aiohttp.DummyCookieJar(), auto_decompress=True)

    async def on_cleanup(app: web.Application) -> None:
        await app["session"].close()

    app = web.Application(client_max_size=64 * 1024 * 1024)
    app.router.add_route("*", "/{tail:.*}", handle)
    app.on_startup.append(on_startup)
    app.on_cleanup.append(on_cleanup)
    return app


async def main() -> None:
    canonical = sys.argv[1].rstrip("/")
    for port in sys.argv[2:]:
        runner = web.AppRunner(make_app(canonical))
        await runner.setup()
        await web.TCPSite(runner, "127.0.0.1", int(port)).start()
        print(f"proxy :{port} -> {canonical}", flush=True)
    await asyncio.Event().wait()


if __name__ == "__main__":
    asyncio.run(main())
