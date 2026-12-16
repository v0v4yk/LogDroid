# LogDroid

English · [Русский](README.ru.md)

LogDroid is an offline Log4j viewer for Android. Open a log or ZIP archive, search messages, and filter events by level or logger.

**[Download the APK](https://github.com/v0v4yk/LogDroid/releases/latest)** · Android 8.0+ · English and Russian

<p>
  <img src="docs/screenshots/log-view-en.jpg" width="270" alt="Log viewer">
  <img src="docs/screenshots/filters-en.jpg" width="270" alt="Filter panel">
</p>

## Open a log

Open a file from LogDroid using the system file picker, or choose **Share → LogDroid** in your file manager. Use search to jump between matching messages and filters to narrow the list by level or logger.

## Supported formats

| Format | How it appears |
| --- | --- |
| Log4j XML in `.log4j` files | Events with decoded messages and stack traces, when present |
| Structured plain-text logs | Events with a timestamp, level, and logger. Continuation lines, including stack traces, stay with the preceding event. |
| Other UTF-8 logs | Line-by-line view |
| ZIP archives | Supported logs can be opened from the archive |

Example of a structured plain-text entry:

```text
2026-12-16 14:32:10,482 [main] ERROR com.example.sync.SyncWorker - Sync failed
```

Each log is limited to 3 GiB after extraction and 12 million events. The import cache and index require additional storage. During import, LogDroid checks for at least 128 MiB of free space.

## Local data and updates

Imported logs and their index stay in the app’s private cache. The import cache is cleared when a new app process starts.

On startup, LogDroid checks GitHub for a newer stable APK. The check sends no log or file information. You can view logs offline.

## License

[Apache 2.0](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)
