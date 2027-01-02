import runpy
import json
import tempfile
import unittest
from unittest.mock import AsyncMock, patch
from pathlib import Path
from types import SimpleNamespace

from telethon import types

module = runpy.run_path(str(Path(__file__).resolve().parents[2] / "main/resources/sync_telegram.py"))
collect, scan = module["collect"], module["scan"]


class IncrementalTest(unittest.IsolatedAsyncioTestCase):
    async def test_idle_check_new_document_and_no_duplicate(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(scan.__globals__, ROOT=Path(tmp)):
            root = Path(tmp)
            (root / "state.json").write_text('{"chat":-123,"uid":42}')
            path = root / "forum.json"
            original = '{"chat":-123,"uid":42,"bot":4,"last":7,"documents":[],"titles":{}}'
            path.write_text(original)
            marker = SimpleNamespace(read_inbox_max_id=1, read_outbox_max_id=7)
            full = SimpleNamespace(full_chat=marker)
            doc = SimpleNamespace(id=8, chat_id=-123, sender_id=4, message="",
                                  reply_to=SimpleNamespace(forum_topic=True, reply_to_top_id=7),
                                  document=SimpleNamespace(size=888), file=SimpleNamespace(name="new.cbz"))
            client = AsyncMock(side_effect=[full, full, SimpleNamespace(messages=[doc]), full])
            client.get_input_entity.return_value = types.InputChannel(123, 0)
            await scan(client, 4, {}, False)
            self.assertEqual(path.read_text(), original)
            marker.read_outbox_max_id = 8
            await scan(client, 4, {}, False)
            await scan(client, 4, {}, False)
            self.assertEqual(client.await_count, 4)
            self.assertEqual(json.loads(path.read_text())["documents"], [[7, 8, 888, "new.cbz", 1]])


class ForumTest(unittest.TestCase):
    def test_only_bot_archives_in_current_forum(self):
        data = dict(chat=-123, bot=4, titles={}, documents=[])

        def message(mid, **overrides):
            attrs = dict(id=mid, chat_id=-123, sender_id=4,
                         reply_to=SimpleNamespace(forum_topic=True, reply_to_top_id=7, reply_to_msg_id=12),
                         file=SimpleNamespace(name="0001_book.cbz.part02"),
                         document=SimpleNamespace(size=777), message="Parte 2/3 de 0001_book.cbz")
            return SimpleNamespace(**{**attrs, **overrides})

        collect(data, [
            message(15, sender_id=5), message(16, chat_id=-100),
            message(17, reply_to=None), message(18, file=SimpleNamespace(name="backup.zip")),
            message(19), message(7, action=types.MessageActionTopicCreate(title="Book", icon_color=0),
                                 document=None, reply_to=None),
            message(20, action=types.MessageActionTopicEdit(title="New"), document=None),
        ])
        self.assertEqual(data["titles"], {"7": "New"})
        self.assertEqual(data["documents"], [[7, 19, 777, "0001_book.cbz.part02", 3]])


if __name__ == "__main__":
    unittest.main()
