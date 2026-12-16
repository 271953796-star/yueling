#!/usr/bin/env python3
"""Single-home MoonBell relay. No media or message persistence."""
import argparse
import asyncio
import hmac
import hashlib
import ipaddress
import json
import os
import re
import secrets
import ssl
from collections import deque
from pathlib import Path


async def close(writer):
    writer.close()
    try:
        await asyncio.wait_for(writer.wait_closed(), 1)
    except (TimeoutError, OSError, ssl.SSLError):
        pass


class Relay:
    def __init__(self, config):
        self.config = config
        self.slots = {"alert": deque(), "media": deque()}
        self.active = 0

    async def handle(self, reader, writer):
        if self.active >= 16:
            await close(writer)
            return
        self.active += 1
        slot = None
        try:
            line = await asyncio.wait_for(reader.readline(), 4)
            fields = line.decode("ascii").strip().split()
            if len(fields) != 5:
                return
            version, channel, role, room, token = fields
            if version != "MB1" or channel not in self.slots or role not in ("home", "mobile"):
                return
            credential = self.config["host_token" if role == "home" else "guest_token"]
            if not hmac.compare_digest(room, self.config["room"]) or not hmac.compare_digest(token, credential):
                return
            slots = self.slots[channel]
            if role == "home":
                maximum = 1 if channel == "alert" else 2
                if len(slots) >= maximum:
                    writer.write(b"BUSY\n")
                    await writer.drain()
                    return
                done = asyncio.get_running_loop().create_future()
                slot = reader, writer, done
                slots.append(slot)
                try:
                    await asyncio.wait_for(asyncio.shield(done), 18)
                except TimeoutError:
                    if slot in slots:
                        return
                    await done
                return
            if not slots:
                writer.write(b"WAIT\n")
                await writer.drain()
                return
            home_reader, home_writer, done = slots.popleft()
            try:
                await self.bridge(home_reader, home_writer, reader, writer)
            finally:
                if not done.done():
                    done.set_result(None)
        except (TimeoutError, UnicodeError, ValueError, OSError):
            pass
        finally:
            if slot is not None and slot in self.slots[channel]:
                self.slots[channel].remove(slot)
            self.active -= 1
            await close(writer)

    @staticmethod
    async def bridge(left_reader, left_writer, right_reader, right_writer):
        async def pump(source, destination):
            while block := await asyncio.wait_for(source.read(65536), 20):
                destination.write(block)
                await asyncio.wait_for(destination.drain(), 8)

        left_writer.write(b"OK\n")
        right_writer.write(b"OK\n")
        await asyncio.wait_for(asyncio.gather(left_writer.drain(), right_writer.drain()), 8)
        tasks = [asyncio.create_task(pump(left_reader, right_writer)),
                 asyncio.create_task(pump(right_reader, left_writer))]
        try:
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)


def init(args):
    host = args.host.lower()
    if re.fullmatch(r"[a-z0-9][a-z0-9.-]{0,251}[a-z0-9]", host) is None or "." not in host:
        raise SystemExit("Enter the public DNS hostname on your TLS certificate.")
    fingerprint = ""
    if args.local_cert:
        try:
            ip = ipaddress.IPv4Address(host)
        except ipaddress.AddressValueError:
            raise SystemExit("--local-cert requires your local IPv4 address.") from None
        if not any(ip in ipaddress.ip_network(network) for network in
                   ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
            raise SystemExit("--local-cert only accepts a private IPv4 address.")
        cert = ssl.PEM_cert_to_DER_cert(Path(args.local_cert).read_text(encoding="ascii"))
        fingerprint = hashlib.sha256(cert).hexdigest()
    settings = {"room": secrets.token_hex(16), "host_token": secrets.token_hex(32),
                "guest_token": secrets.token_hex(32)}
    fd = os.open(args.config, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as output:
        json.dump(settings, output)
    fields = (host, str(args.port), settings["room"], settings["host_token"], settings["guest_token"])
    print(("mb-host2:" if fingerprint else "mb-host1:") + ":".join(fields)
          + (":" + fingerprint if fingerprint else ""))


async def serve(args):
    config = json.loads(Path(args.config).read_text(encoding="utf-8"))
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(args.cert, args.key)
    relay = Relay(config)
    server = await asyncio.start_server(relay.handle, args.bind, args.port, ssl=context,
                                        ssl_handshake_timeout=6, limit=1024)
    async with server:
        await server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    setup = commands.add_parser("init")
    setup.add_argument("--host", required=True)
    setup.add_argument("--port", type=int, default=443)
    setup.add_argument("--config", default="room.json")
    setup.add_argument("--local-cert", help="Pin this certificate for a private IPv4 host.")
    start = commands.add_parser("serve")
    start.add_argument("--config", default="room.json")
    start.add_argument("--bind", default="0.0.0.0")
    start.add_argument("--port", type=int, default=443)
    start.add_argument("--cert", required=True)
    start.add_argument("--key", required=True)
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("Invalid TCP port")
    if args.command == "init":
        init(args)
    else:
        asyncio.run(serve(args))


if __name__ == "__main__":
    main()
