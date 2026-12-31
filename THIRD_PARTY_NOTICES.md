# Provider source attribution

`Genral.kt`, `GenralApi.kt`, and `GenralResolver.kt` adapt the live catalog, metadata and stream resolution portions of AnaStream's `GenralTvSource.kt`, `GenralTvModels.kt`, `GenralTvApi.kt`, and `GenralTvResolver.kt` at revision `be364833c330930ccde8bda415d830dbaf21536b`.

Copyright © 2026 Bmak7 and AnaStream contributors. Those adaptations are distributed under **GPL-3.0-only**; see [the license text](licenses/GPL-3.0-only). Each catalog release containing GENRAL TV includes `catalog-REVISION-source.zip` with the provider source, API, tests, Gradle wrapper, build configuration and packaging/signing scripts. Private signing keys and local configuration are excluded. Build requirements and exact dependency versions are recorded in the included README and Gradle files.

The extension uses Kotlin, OkHttp/Okio and the Android JSON API supplied by the AnaShot host; their upstream licenses and notices remain applicable. This notice does not change the licensing of unrelated source files. Provider names and artwork remain the property of their respective owners.

`DramaLiveApi.kt` adapts the FG catalog protocol and primary/backup stream descriptor handling from AnaStream’s `DramaLiveSource.kt` working tree repair dated 2026-12-31. Copyright © 2026 Bmak7 and AnaStream contributors. This adaptation is GPL-3.0-only and its corresponding source, tests and build inputs are included in each catalog source archive under the same release process described above.
