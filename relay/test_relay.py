"""Loopback tests for relay routing; payloads are treated as opaque bytes."""
import asyncio
import contextlib
import unittest

from relay import Relay


class RelayTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.config = {"room": "a" * 32, "host_token": "b" * 64, "guest_token": "c" * 64}
        self.relay = Relay(self.config)
        self.server = await asyncio.start_server(self.relay.handle, "127.0.0.1", 0, limit=1024)
        self.port = self.server.sockets[0].getsockname()[1]
        self.clients = []

    async def asyncTearDown(self):
        for writer in self.clients:
            writer.close()
            with contextlib.suppress(OSError):
                await writer.wait_closed()
        self.server.close()
        await self.server.wait_closed()

    async def connect(self, role, channel="alert", credential=None):
        reader, writer = await asyncio.open_connection("127.0.0.1", self.port)
        self.clients.append(writer)
        expected = self.config["host_token" if role == "home" else "guest_token"]
        token = credential or expected
        writer.write(f"MB1 {channel} {role} {self.config['room']} {token}\n".encode())
        await writer.drain()
        return reader, writer

    async def wait_slot(self, channel="alert"):
        for _ in range(20):
            if self.relay.slots[channel]:
                return
            await asyncio.sleep(0.005)
        self.fail("home connection was not registered")

    async def test_requires_correct_role_token(self):
        reader, _ = await self.connect("home", credential=self.config["guest_token"])
        self.assertEqual(await asyncio.wait_for(reader.read(100), 1), b"")
        self.assertFalse(self.relay.slots["alert"])

    async def test_reports_room_offline(self):
        reader, _ = await self.connect("mobile")
        self.assertEqual(await asyncio.wait_for(reader.readline(), 1), b"WAIT\n")

    async def test_separates_alerts_from_media_and_bridges_both_directions(self):
        home_in, home_out = await self.connect("home")
        await self.wait_slot()
        media_offline, _ = await self.connect("mobile", "media")
        self.assertEqual(await asyncio.wait_for(media_offline.readline(), 1), b"WAIT\n")
        mobile_in, mobile_out = await self.connect("mobile")
        self.assertEqual(await asyncio.wait_for(home_in.readline(), 1), b"OK\n")
        self.assertEqual(await asyncio.wait_for(mobile_in.readline(), 1), b"OK\n")
        payloads = [(home_out, mobile_in, bytes(range(256)) * 1000),
                    (mobile_out, home_in, b"\x00\x01\xff\nopaque")]
        for sender, recipient, payload in payloads:
            sender.write(payload)
            await sender.drain()
            self.assertEqual(await asyncio.wait_for(recipient.readexactly(len(payload)), 2), payload)
        mobile_out.close()
        self.assertEqual(await asyncio.wait_for(home_in.read(1), 1), b"")

    async def test_new_connection_can_recover_after_disconnect(self):
        for _ in range(2):
            home_in, _ = await self.connect("home")
            await self.wait_slot()
            mobile_in, mobile_out = await self.connect("mobile")
            self.assertEqual(await asyncio.wait_for(home_in.readline(), 1), b"OK\n")
            self.assertEqual(await asyncio.wait_for(mobile_in.readline(), 1), b"OK\n")
            mobile_out.close()
            self.assertEqual(await asyncio.wait_for(home_in.read(1), 1), b"")


if __name__ == "__main__":
    unittest.main()
