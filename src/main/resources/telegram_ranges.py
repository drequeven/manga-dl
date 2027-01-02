"""Private pipe worker, one in-memory bot session per process."""

import asyncio
import json
import struct
import sys
import time
from collections import OrderedDict


class Documents:
    def __init__(self, client):
        self.client = client
        self.recent = OrderedDict()
        self.blocks = OrderedDict()

    async def prime(self, chat, *ids):
        now = time.monotonic()
        missing = [mid for mid in ids if (chat, mid) not in self.recent or
                   now - self.recent[chat, mid][0] >= 600]
        if not missing:
            return
        messages = await self.client.get_messages(chat, ids=missing)
        for msg in messages:
            if msg and msg.chat_id == chat and msg.id in missing and msg.document:
                self.recent[chat, msg.id] = now, msg.document
                self.recent.move_to_end((chat, msg.id))
        while len(self.recent) > 128:
            self.recent.popitem(last=False)

    async def read(self, chat, message, offset, length):
        key = chat, message
        timestamp, doc = self.recent.pop(key, (0, None))
        if doc is None or time.monotonic() - timestamp >= 600:
            msg = await self.client.get_messages(chat, ids=message)
            # For non-channel peers Telegram can resolve a message by ID alone.
            if not msg or msg.chat_id != chat or msg.id != message or not msg.document:
                raise ValueError()
            doc = msg.document
            timestamp = time.monotonic()
        if length == 0:
            result = doc.size, b""
        else:
            if offset < 0 or not 0 < length <= 8 * 1024**2 or offset + length > doc.size:
                raise ValueError()
            # Align each request to a Telegram block, trimming only its edges.
            block = 512 * 1024
            data = bytearray()
            # ZIP headers and page bodies often share the same network block.
            for start in range(offset - offset % block, offset + length, block):
                cache_key = key, timestamp, start
                part = self.blocks.pop(cache_key, None)
                if part is None:
                    stream = self.client.iter_download(doc, offset=start, request_size=block)
                    try:
                        part = await anext(aiter(stream), b"")
                    finally:
                        await stream.close()
                    if len(part) != min(block, doc.size - start):
                        raise EOFError()
                self.blocks[cache_key] = part
                if len(self.blocks) > 8:
                    self.blocks.popitem(last=False)
                data.extend(part[max(0, offset - start):offset + length - start])
            if len(data) != length:
                raise EOFError()
            result = length, data
        self.recent[key] = timestamp, doc
        if len(self.recent) > 128:
            self.recent.popitem(last=False)
        return result


async def serve():
    from telethon import TelegramClient, errors
    from telethon.sessions import MemorySession

    source, sink = sys.stdin.buffer, sys.stdout.buffer
    config = json.loads(source.readline())
    client = TelegramClient(MemorySession(), config["id"], config["hash"],
                            receive_updates=False, flood_sleep_threshold=0,
                            connection_retries=1, request_retries=1)
    docs = Documents(client)
    try:
        while line := await asyncio.to_thread(source.readline):
            try:
                if not client.is_connected() or not await client.is_user_authorized():
                    await client.start(bot_token=config["token"])
                if line.startswith(b"warm "):
                    await docs.prime(*map(int, line.split()[1:]))
                    status, payload = 1, b""
                else:
                    status, payload = await docs.read(*map(int, line.split()))
            except errors.FloodWaitError as error:
                status, payload = -max(1, error.seconds), b""
            except Exception:
                status, payload = 0, b""
            sink.write(struct.pack(">q", status))
            sink.write(payload)
            sink.flush()
    finally:
        await client.disconnect()


if __name__ == "__main__":
    asyncio.run(serve())
