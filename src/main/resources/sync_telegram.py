"""Read-only import of this bot's forum documents into the local catalog."""
import asyncio
import json
import logging
import re
import sys
from pathlib import Path

from telethon import TelegramClient, errors, functions, types
from telethon.sessions import MemorySession

ROOT = Path("telegram-data")


def collect(data, messages):
    for msg in sorted(messages, key=lambda m: m.id):
        if getattr(msg, "chat_id", None) != data["chat"]:
            continue
        action = getattr(msg, "action", None)
        reply = getattr(msg, "reply_to", None)
        if isinstance(action, types.MessageActionTopicCreate):
            data["titles"][str(msg.id)] = action.title
        if not reply or not getattr(reply, "forum_topic", False):
            continue
        thread = reply.reply_to_top_id or reply.reply_to_msg_id
        if isinstance(action, types.MessageActionTopicEdit) and action.title:
            data["titles"][str(thread)] = action.title
        if msg.sender_id != data["bot"] or not getattr(msg, "document", None):
            continue
        name = msg.file.name or ""
        if not re.fullmatch(r".+\.cbz(?:\.part\d+)?", name, re.I):
            continue
        part = re.match(r"Parte (\d+)/(\d+) de ", msg.message or "")
        data["documents"].append([thread, msg.id, msg.document.size, name,
                                  int(part[2]) if part else 1])


def save(path, data):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf8")
    tmp.replace(path)


async def scan(c, bot_id, config, rebuild):
    state = json.loads((ROOT / "state.json").read_text(encoding="utf8"))
    chat, owner = int(state["chat"]), int(state["uid"])
    if chat >= 0 or owner <= 0 or int(config.get("owner", owner)) != owner:
        raise ValueError("owner")
    peer = await c.get_input_entity(chat)
    full = (await c(functions.channels.GetFullChannelRequest(peer))).full_chat
    limit = max(full.read_inbox_max_id, full.read_outbox_max_id)
    path = ROOT / "forum.json"
    checkpoint = ROOT / "forum.partial.json"
    source = checkpoint if checkpoint.exists() else path
    data = dict(chat=chat, uid=owner, bot=bot_id, last=0, titles={}, documents=[])
    if source.exists() and not rebuild:
        old = json.loads(source.read_text(encoding="utf8"))
        if all(old[k] == data[k] for k in ("chat", "uid", "bot")):
            data = old
    print(data["last"], limit, len(data["documents"]), flush=True)
    if limit < data["last"] or limit < 1:
        raise ValueError("interval")
    while data["last"] < limit:
        end = min(data["last"] + 100, limit)
        ids = list(range(data["last"] + 1, end + 1))
        result = await c(functions.channels.GetMessagesRequest(peer, ids))
        collect(data, result.messages)
        data["last"] = end
        save(checkpoint, data)
        print(end, limit, len(data["documents"]), flush=True)
        if end < limit:
            await asyncio.sleep(1.1)
    if checkpoint.exists():
        checkpoint.replace(path)


async def sync(config):
    c = TelegramClient(MemorySession(), config["id"], config["hash"], receive_updates=False,
                       flood_sleep_threshold=120, request_retries=4)
    try:
        await c.start(bot_token=config["token"])
        bot = await c.get_me()
        if not bot.bot:
            raise ValueError("bot")
        while line := await asyncio.to_thread(sys.stdin.buffer.readline):
            try:
                if not c.is_connected():
                    await c.connect()
                await scan(c, bot.id, config, line.strip() == b"rebuild")
                print("done", flush=True)
            except errors.FloodWaitError as exc:
                print("wait", max(1, exc.seconds), flush=True)
            except Exception:
                print("failed", flush=True)
    finally:
        await c.disconnect()


if __name__ == "__main__":
    logging.disable(logging.CRITICAL)
    try:
        asyncio.run(sync(json.loads(sys.stdin.buffer.readline())))
    except errors.FloodWaitError as exc:
        print("wait", max(1, exc.seconds), flush=True)
    except Exception as exc:
        sys.exit(f"Falha na sincronização ({type(exc).__name__}). Confira o estado e as credenciais.")
