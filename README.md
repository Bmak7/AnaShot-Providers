# AnaShot extensions

Independent Android extensions for [AnaShot](https://github.com/Bmak7/AnaShot) on phones and TVs. Each module ships as a small DEX JAR. The app checks the [signed catalog](https://github.com/Bmak7/AnaShot-Providers/releases/latest/download/providers.json) at startup and periodically. New extensions and fixes can ship independently of the APK.

## Included extensions

| Extension | Matches | Channels | Details |
| --- | --- | --- | --- |
| [YacineTV](providers/src/main/kotlin/adapters/Yacine.kt) | Live & upcoming events | Categories & channels | Automatic Firebase Remote Config + routing discovery and payload decryption |
| [OS TV](providers/src/main/kotlin/adapters/Oscar.kt) | Today’s matches | All paginated channels | Automatic domain discovery, IronGuard headers, and per-installation V3 ECDSA + AES-256-GCM playback session |

Both extensions work out of the box with automatic endpoint discovery. An optional custom HTTPS endpoint override is also supported via **Settings → Providers → Configure**.

## Build and contribute

Use JDK 17, Python 3, Android SDK platform 35 and build-tools 35.0.0 with `ANDROID_HOME` set.

```sh
./gradlew :providers:test
python3 tools/package.py 3
```

The unsigned build writes JARs and a human-readable manifest to `build/catalog-3/`. Each revision uses a fresh directory. Only signed catalogs are installable. The host provides Kotlin, OkHttp, Android JSON and the [v2 API](provider-api/src/main/kotlin/app/anashot/api) at runtime. Keep that API in sync with AnaShot.

1. Add a public class in `providers/src/main/kotlin/adapters` with a no-argument constructor, a stable ID, positive version and offline self-test. Implement `MatchProvider`, `ChannelProvider`, `ChannelsOnly`, `ScoresOnly`, or `StatefulProvider`. Return opaque playback references.
2. Register the entry point in [extensions.json](extensions.json). Include any shared top-level classes in its package list. Add tests and bump every affected version whenever the packaged bytes change.
3. Review the source, run tests and compare each module digest with the last release. Providers run in the app process with its permissions. Only trusted code should be signed.
4. For a release, use a strictly higher catalog revision, run `python3 tools/package.py REVISION --key /path/to/private.pem` locally and upload all generated assets to a GitHub release tagged `catalog-REVISION`. Mark it latest. The public key is pinned in AnaShot. Keep its private counterpart offline and backed up. Never submit keys to GitHub.
5. Renew the catalog before its 180-day expiry. To retire an extension, publish its entry with `"revoked": true`. A later replacement needs a higher version.
