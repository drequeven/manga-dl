# Telegram library implementation record

Reference reviewed at [SkyLocker 8b874b6](https://github.com/tanmayxverma/skylocker/tree/8b874b66f7b9bc56b1ad7b97f99ffa7f6a5da432), AGPL-3.0-or-later. Implement independently in manga-dl. Preserve existing topics, bot delivery, PC sync and offline use.

## Feature inventory and milestones

1. Optional MTProto file access for large documents, keeping Bot API commands and existing downloads working.
2. Persistent SQLite library index with import from existing bot history, including multipart and bundled chapters. Preserve state.json for bot state and recovery.
3. Remote reading from Telegram in the local catalog. Support opening individual pages without first downloading the entire archive where range reads are available.
4. Bounded parallel prefetch in order, limited LRU cache and automatic metadata backups with recovery instructions.
5. Multiple transfer bots with independent cooldowns and message access checks. Bot file IDs are specific to a bot.
6. Read-only WebDAV for mounting the library.

Related SkyLocker ideas to revisit separately include storage mirroring, encrypted payloads, resumable uploads, SFTP, sharing, browser account mode and folder management.

## Verification

Test imports and recovery, page order, bundles, missing data, transfer failures, cache bounds and offline fallback. Keep credentials out of the web UI, logs and repository. Record shipped scope and remaining work here.

## Implemented

All six milestones have a first implementation. The local Telegram tab uses a derived SQLite index, original bot records and a range-based ZIP32 reader. The server caches up to five archives with up to 4 MiB of pages each. The browser prepares the next four manga chapters with a 96 MiB temporary image cache, prioritizing their opening pages. The optional Python worker caches eight 512 KiB blocks per bot. Bot API fallback caches three complete parts on disk. WebDAV serves original archives on loopback with a separate password. See [setup](README.md#biblioteca-do-telegram), [transport](MTProto.md) and [recovery](INDEX.md).

The command bot and PC combo protocol still use the Bot API. Bot history remains authoritative. Metadata backups are local, so loss of the entire VM still requires an external copy. The PC queue does not replicate the whole library. The Telegram tab can supplement local history with a resumable MTProto scan of the bot's own forum documents. The read-only scan uses the current group and the server's read markers. It writes a separate manifest and never edits bot history. See [forum recovery](INDEX.md).

The catalog now checks the group at startup and every 60 seconds with one persistent MTProto session, sharing the scan lock with manual requests. The open tab checks file revisions every 10 seconds. Set `MANGA_DL_AUTO_SYNC=0` to opt out of scheduled Telegram access. The catalog catches up when reopened.

Run `gradlew test installDist vmPortable`, `node --test src/test/js/catalog.test.cjs` and `python -I -m unittest discover -s src/test/python` in the Telethon environment. Verify live access with a chapter in the Telegram tab. The configuration indicator alone does not confirm connectivity.
