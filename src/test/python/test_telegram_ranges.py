import runpy
import unittest
from pathlib import Path
from types import SimpleNamespace

HELPER = Path(__file__).resolve().parents[2] / "main/resources/telegram_ranges.py"
Documents = runpy.run_path(str(HELPER))["Documents"]


class FakeClient:
    content = bytes(range(256)) * 3000
    lookups = 0
    closed = False
    truncate = False

    async def get_messages(self, chat, ids):
        self.lookups += 1
        if isinstance(ids, list):
            return [SimpleNamespace(chat_id=-4, id=mid, document=SimpleNamespace(size=len(self.content)))
                    for mid in ids]
        return SimpleNamespace(chat_id=-4, id=ids, document=SimpleNamespace(size=len(self.content)))

    def iter_download(self, doc, offset, request_size):
        self.offset = offset
        self.block = request_size
        return self

    def __aiter__(self):
        return self

    async def __anext__(self):
        if self.truncate or self.offset >= len(self.content):
            raise StopAsyncIteration
        start = self.offset
        self.offset += self.block
        return self.content[start:self.offset]

    async def close(self):
        self.closed = True


class RangeTest(unittest.IsolatedAsyncioTestCase):
    async def test_batch_covers_the_reader_window_and_is_scoped_to_chat(self):
        client = FakeClient()
        docs = Documents(client)
        await docs.prime(-4, 1, 2, 3, 4, 5)
        await docs.prime(-4, 2, 3)
        for mid in range(1, 6):
            self.assertEqual(await docs.read(-4, mid, 10, 10), (10, client.content[10:20]))
        self.assertEqual(client.lookups, 1)
        await docs.prime(-5, 1, 2)
        self.assertNotIn((-5, 1), docs.recent)

    async def test_unaligned_read_crosses_block_and_reuses_metadata(self):
        client = FakeClient()
        docs = Documents(client)
        self.assertEqual(await docs.read(-4, 1, 0, 0), (len(client.content), b""))
        start = 512 * 1024 - 3
        self.assertEqual(await docs.read(-4, 1, start, 9), (9, client.content[start:start + 9]))
        self.assertTrue(client.closed)
        self.assertEqual(client.lookups, 1)
        client.truncate = True
        self.assertEqual(await docs.read(-4, 1, 12, 3), (3, client.content[12:15]))

    async def test_wrong_chat_out_of_bounds_and_short_response(self):
        client = FakeClient()
        docs = Documents(client)
        with self.assertRaises(ValueError):
            await docs.read(-5, 1, 0, 9)
        with self.assertRaises(ValueError):
            await docs.read(-4, 1, len(client.content), 1)
        client.truncate = True
        with self.assertRaises(EOFError):
            await docs.read(-4, 1, 0, 9)
        self.assertTrue(client.closed)


if __name__ == "__main__":
    unittest.main()
