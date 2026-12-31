# AnaShot extensions

Independent Android extensions for [AnaShot](https://github.com/Bmak7/AnaShot) on phones and TVs. Each module ships as a small DEX JAR. The app checks the [signed catalog](https://github.com/Bmak7/AnaShot-Providers/releases/latest/download/providers.json) at startup and periodically. New extensions and fixes can ship independently of the APK.

## Included extensions

| Extension | Matches | Channels | Details |
| --- | --- | --- | --- |
| [YacineTV](providers/src/main/kotlin/adapters/Yacine.kt) | Live & upcoming events | Categories & channels | Automatic Firebase Remote Config + routing discovery and payload decryption |
| [OS TV](providers/src/main/kotlin/adapters/Oscar.kt) | Today’s matches | All paginated channels | Automatic domain discovery, IronGuard headers, and per-installation V3 ECDSA + AES-256-GCM playback session |
| [GENRAL TV](providers/src/main/kotlin/adapters/Genral.kt) | Today’s fixtures and reported live status | Paginated live channels and category artwork | Automatic endpoint discovery, provider-owned installation identity, and fresh stream resolution |
| [KoraPlus](providers/src/main/kotlin/adapters/KoraPlus.kt) | Today’s matches, live scores and badges | Match broadcasts only | Opens the official [KoraPlus web player](https://www.kora.plus/tv) for listed live games |
| [Drama Live](providers/src/main/kotlin/adapters/DramaLive.kt) | — | Grouped FG live channels or a custom playlist | Native FG catalog, fresh primary/backup servers, HLS segment URL rules |

### Drama Live v3

The provider starts with FG code `232425` and reads Drama Live 13.0.4's native catalog. It refreshes catalog and redirect locations from server settings, resolves each channel freshly, and keeps primary/backup quality labels and playback headers. This replaces the unavailable public M3U export for FG codes.

Refresh the signed provider catalog after a release, then open **Channels → Drama Live**. Configuration is optional. Newer host configuration screens accept a bare FG code or an older `fgcode.org/CODE` link. Hosts that require HTTPS configuration can use `https://fgcode.store/link/api.php/get?code=YOUR_CODE`; the extension recognizes this as a native FG code. A different full HTTPS playlist URL still uses the existing M3U parser, including VLC options, URL-suffix headers, groups and cold playback resolution.

AnaShot API v2 displays at most 2,000 channels. The native provider loads the leading twelve FG categories (most watched, regional, sports and Arabic TV groups) and interleaves them within that limit so a large country catalog cannot crowd out the remaining groups. The catalog is cached for two minutes; HTTP 429 responses honor the service’s retry interval. Loading all 265 FG topics at once exceeds the service’s request budget and the flat v2 host cannot offer AnaStream’s category-on-demand interface. It carries opaque channel IDs through to playback and fetches transient stream URLs only when resolving a channel. Films, series and match schedules are outside this channel provider.

For advanced HLS streams with `.html` playlists and segment URL replacement rules, a provider-owned loopback relay serves rewritten manifests and streams segments without buffering them in full. It supports nested playlists, byte ranges and origin-scoped credentials. The relay is bound to `127.0.0.1`, uses opaque routes, bounds sessions, routes, request headers and concurrency, and closes after ten idle minutes. Existing host API DTOs do not change. Unsupported DRM and obvious web-only descriptors are omitted while their playable backups remain available.

Run `./gradlew :providers:dramaLiveSmoke` separately for live FG catalog, direct HLS, redirected HLS and rewritten segment HEAD checks. These checks print counts/status codes without exposing transient playback URLs. Unit tests remain offline.

KoraPlus uses the public schedule in the device time zone. Run `./gradlew :providers:koraPlusSmoke` to check the live feed. The extension implements API v2 `ScoresOnly`. For an available browser broadcast, it sets `hasStream` and supplies a stable `web:https://` reference to a public watch page. Older hosts display scores only. The extension never stores player sessions or feeds web pages into the native player.

The other three extensions use automatic endpoint discovery. An optional custom HTTPS endpoint override is also supported via **Settings → Providers → Configure**.

GENRAL TV v1 uses Provider API v2, so existing AnaShot 0.6.1 installations receive it through **Settings → Check for updates** without installing another APK. It includes direct HLS/DASH/video streams, the catalog's signed and multi-host routes, and statically resolvable embeds. Variants requiring DRM, a browser runtime, Brightcove, or playlist rewriting are omitted because the current host API cannot describe those capabilities. Films and series are excluded. Live scores and minutes are shown only when the feed reports them; a past kickoff alone does not establish live status.

## Build and contribute

Use JDK 17, Python 3, Android SDK platform 35 and build-tools 35.0.0 with `ANDROID_HOME` set.

```sh
./gradlew :providers:test
ANDROID_HOME=/path/to/android-sdk python3 tools/package.py 4
```

The unsigned build writes JARs, a human-readable manifest, and a corresponding source archive to `build/catalog-4/`. Each revision uses a fresh directory. Only signed catalogs are installable. The host provides Kotlin, OkHttp, Android JSON and the [v2 API](provider-api/src/main/kotlin/app/anashot/api) at runtime. Keep that API in sync with AnaShot.

The offline suite includes GENRAL TV catalog parsing, metadata, installation persistence, endpoint discovery, fresh resolution and supported playback variants. Run `./gradlew :providers:genralSmoke` separately to probe its current live service; that check prints counts and stream formats without exposing transient playback URLs.

1. Add a public class in `providers/src/main/kotlin/adapters` with a no-argument constructor, a stable ID, positive version and offline self-test. Implement `MatchProvider`, `ChannelProvider`, `ChannelsOnly`, `ScoresOnly`, or `StatefulProvider`. Return opaque playback references.
2. Register the entry point in [extensions.json](extensions.json). Include any shared top-level classes in its package list. Add tests and bump every affected version whenever the packaged bytes change.
3. Review the source, run tests and compare each module digest with the last release. Providers run in the app process with its permissions. Only trusted code should be signed.
4. For a release, use a strictly higher catalog revision, run `python3 tools/package.py REVISION --key /path/to/private.pem` locally and upload all generated assets to a GitHub release tagged `catalog-REVISION`. Mark it latest. The public key is pinned in AnaShot. Keep its private counterpart offline and backed up. Never submit keys to GitHub.
5. Renew the catalog before its 180-day expiry. To retire an extension, publish its entry with `"revoked": true`. A later replacement needs a higher version.

See [third-party notices](THIRD_PARTY_NOTICES.md) for the GPL-3.0-only AnaStream code adapted by GENRAL TV. Catalog releases include its corresponding source and license.
