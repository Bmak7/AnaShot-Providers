# AnaShot extensions

Independent Android extensions for [AnaShot](https://github.com/Bmak7/AnaShot) on phones and TVs. Each module ships as a small DEX JAR. The app checks the [signed catalog](https://github.com/Bmak7/AnaShot-Providers/releases/latest/download/providers.json) at startup and periodically. New extensions and fixes can ship independently of the APK.

## Included extensions

| Extension | Matches | Channels | Setup |
| --- | --- | --- | --- |
| [ESPN Football](providers/src/main/kotlin/adapters/Football.kt) | Live scores and fixtures | — | Uses the [public soccer scoreboard](https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard?limit=200). No video |
| [Gulf Sports](providers/src/main/kotlin/adapters/Sports.kt) | — | Oman Sports TV, KTV Sport Plus, Bahrain Sports 1 and 2 | Public HTTPS HLS streams listed by [IPTV-org](https://iptv-org.github.io/iptv/categories/sports.m3u). Availability varies by time and region |
| [YacineTV](providers/src/main/kotlin/adapters/Yacine.kt) | Events | Categories and channels | Requires an authorized compatible JSON feed |
| [OS TV](providers/src/main/kotlin/adapters/Oscar.kt) | Today’s matches | Channel list | Requires an authorized compatible JSON feed |

The last two modules implement feed formats. They do not include third-party app credentials, subscriptions or an upstream service. In AnaShot 0.5 or later, open **Settings → Extensions → Configure**, enter the compatible HTTPS base URL and save. Leave it blank to clear the override. No account information belongs in this repository.

### Feed formats

- YacineTV reads `/events` and `/categories`. Category children come from `/categories/{id}` and stations from `/categories/{id}/channels`. A station or event resolves through `/channel/{id}` or `/event/{id}`. Return JSON arrays under `data` or, for streams, `links`.
- OS TV reads `/v2/home.php?app_version=18`, joins the `today_matches` section to `/channels/?page=1&limit=200` by unique channel name, reads `/v3/channels/show.php?id={id}`, and posts the chosen channel and link IDs to `/v3/resolve.php`.
- Include a named home and away team, a stable ID, and a status or start and end times. Use epoch seconds or milliseconds. Playback requires HTTPS HLS or DASH. Hidden or restricted streams must be excluded by the feed. See [parser tests](providers/src/test/kotlin/adapters) for accepted fields.

## Build and contribute

Use JDK 17, Python 3, Android SDK platform 35 and build-tools 35.0.0 with `ANDROID_HOME` set.

```sh
./gradlew :providers:test
python3 tools/package.py 1
```

The unsigned build writes JARs and a human-readable manifest to `build/catalog-1/`. Each revision uses a fresh directory. Only signed catalogs are installable. The host provides Kotlin, Android JSON and the [v1 API](provider-api/src/main/kotlin/app/anashot/api) at runtime. Keep that API in sync with AnaShot.

1. Add a public class in `providers/src/main/kotlin/adapters` with a no-argument constructor, a stable ID, positive version and offline self-test. Implement `MatchProvider`, `ChannelProvider`, `ChannelsOnly` or `ScoresOnly`. Return opaque playback references.
2. Register the entry point in [extensions.json](extensions.json). Include any shared top-level classes in its package list. Add tests and bump every affected version whenever the packaged bytes change.
3. Review the source, run tests and compare each module digest with the last release. Providers run in the app process with its permissions. Only trusted code should be signed.
4. For a release, use a strictly higher catalog revision, run `python3 tools/package.py REVISION --key /path/to/private.pem` locally and upload all generated assets to a GitHub release tagged `catalog-REVISION`. Mark it latest. The public key is pinned in AnaShot. Keep its private counterpart offline and backed up. Never submit keys to GitHub.
5. Renew the catalog before its 180-day expiry. To retire an extension, publish its entry with `"revoked": true`. A later replacement needs a higher version.

This is an independent project. Provider names identify compatibility and sources. Coverage, feeds and stream availability may change.
