# ChunkTech format version 2 in the Android app (LNS Browser)

Branch `chunk-v2-read`, from `android-0550` at 7be39be (app 0.5.52). No version bump, no release, nothing installed.
Spec: `zone-study/chunk-v2/SPEC.md` ("Version 2"); reference: `zone-study/chunk-v2/core/src/lib.rs`.

## What changed

- `android/app/src/main/java/io/github/jefdiesel/logosnode/LezChunk.kt` (the only lez-chunk reader; the Python
  side has none)
  - Manifest v2: `encoding: u8`, `original_size: u64` after `piece_txs`; the version byte picks the layout; other
    versions decode with the v1 layout and are refused; other encodings refused. The validation rules match the
    Rust core's `validate_manifest`.
  - Pieces up to 458,752 bytes (`MAX_PIECE`); a v1 manifest still only allows `piece_size` up to 65,536.
  - Verify order: every leaf, the Merkle root and the stored length over the STORED bytes, then (encoding 1)
    `zstdDecompressCapped`: streaming decode that refuses as soon as the output would pass `original_size`, with a
    buffer that grows from 64 KiB (never sized from `original_size`), then length == `original_size`, then
    SHA-256 == `file_sha256`. Any decoder error (bad, truncated or trailing bytes, native library missing) is a
    refusal (`ZstdRefusedException`, shown as "This file's compressed data doesn't match its manifest.").
  - zstd window limit 2^27, libzstd's default and what the Rust reference uses, so this reader opens every stream
    the others do (tested with a streamed `--long=27` frame that has no content size). Memory bound: the decoder's
    own buffer is at most 128 MiB of native memory for such a frame; the output is capped at `original_size`.
  - Browser cap (8 MiB, 128 pieces) applies to `original_size` as well as the stored size, before any piece is
    fetched. The verified cache hit compares with `original_size`; `probeManifestSize` returns `original_size`.
  - RPC reply cap 512 KiB → 1 MiB and root-message cap 256 KiB → 512 KiB, so a full 448 KiB piece transaction
    (about 612 KB of base64) can be read at all.
- Program ids: `app/lez04.json` (the app's one network profile) now has a `lez_chunk` LIST at the top and in the
  `official` preset: `G6P3usoP91WiTi8ZnvtMLfPgayK5z8wCtoXqC4uJmCHE` (version 1 program) and
  `Gh1qTEPBjXcSTrWFuyG5vH3WqtKYesMCHoALGCjKCRVb` (the version 2 lean program, deployed on the LEZ testnet
  2026-12-07, blocks 8761-8767; added at the coordinator's word, not read from the chain here). Both are accepted.
  `lez_chunk_note` says what each is and where a further id goes.
  `LnsNameResolver.loadConfig` reads the list (or one id as text, as older profiles have it), drops invalid
  entries, and still clears it when the override points at another RPC. `Lez04Config.lezChunkPrograms`,
  `SiteLoader.defaultChunkPrograms`, `LezChunkByteSource`, `fetchAndVerify` and `probeManifestSize` take the list:
  a manifest sent to any listed program is read; pieces must still go to the manifest's own program. A name's
  `chunk.program` record still narrows to that one id. Empty list = not pinned (as before with no profile); a
  malformed id refuses.
- `app/release.json`: rewritten by `tools/release.py write` for the new `lez04.json` hash (web app version unchanged,
  0.9.50).
- `android/app/build.gradle.kts`: `com.github.luben:zstd-jni:1.5.7-12@aar` (implementation) and the plain jar
  (testImplementation). Why: the standard JVM binding of the reference C libzstd (continuously fuzzed), maintained,
  no transitive dependencies, an Android AAR with an arm64-v8a `.so` (16 KB page aligned, checked), BSD-2. A pure-Java
  decoder was not evaluated in this session (aircompressor, the best-known one, is not built for Android). Why 1.5.7-12
  (2026-07-26) and not the newest (1.5.7-29 / 1.6.0-1): every AAR from 1.5.7-13 on declares minCompileSdk 37, which
  fails `checkDebugAarMetadata` with this project's compileSdk 36 / AGP 8.13 (tried on the Mini). Same libzstd 1.5.7.
  sha256: aar d941f350…9bf2, jar 33661c94…3f0c. Adds about 0.6 MB (`lib/arm64-v8a/libzstd-jni-1.5.7-12.so`) to the APK.
  Moving to a newer zstd-jni needs compileSdk 37 first.
- `BrowserActivity.kt`, `LnsVerifier.kt`, tests: the list instead of the single id.
- One comment in `LezChunk.kt` said "LEZ v0.4.1"; `tests/lez_versions_test.py` (no version strings outside the
  profile) failed on it already at 7be39be. Now "LEZ 0.4.1".

## Tests

`android/app/src/test/java/io/github/jefdiesel/logosnode/LezChunkV2Test.kt`, fixture
`android/app/src/test/resources/lezchunk/vectors-v2.json` (= `zone-study/chunk-v2/vectors.json` at 318708d):
v1 vectors + tamper cases, v1 manifests byte for byte, v2 vectors (zstd and raw) decoded, re-encoded and verified;
version/encoding/piece-size rules; unknown version and encoding on the wire; a 458,753-byte piece refused; zip bomb
(8 MiB of zeros declared as 1,000 bytes) refused, directly and through the RPC; wrong `original_size` (±1) refused;
corrupted piece refused by the root before any decode; corrupt stream under a matching root refused; a v2 zstd
file with a full 458,752-byte piece through `fetchAndVerify`, the cache, the size probe and `LezChunkByteSource`;
a compressed page through `SiteLoader` by CID; `original_size` over the cap refused with no piece fetched; program
list (second id accepted, unlisted refused, malformed refuses, pieces bound to the manifest's program); the
shipped `lez04.json` gives a non-empty list; a full piece transaction through the real `HttpTransactionFetcher`
on a loopback socket.

Build and test (on the Mini, own folder, never on the MacBook):

```sh
rsync -a --delete --exclude .git --exclude build/ --exclude .gradle/ ~/logos/chunkv2-android/ minim4:/Volumes/exos162/logos/neon-build-pc/chunkv2-android/
ssh minim4 'source /Volumes/exos162/logos/dev/android-build/env.sh && cd /Volumes/exos162/logos/neon-build-pc/chunkv2-android && gradle --no-daemon -p android -PnodeVariant=api :app:testDebugUnitTest'
```

Python (here): `python3 tools/release.py check`, `python3 tests/lez_versions_test.py`, `python3 tests/net04_test.py`.

## Results

On the Mini (2026-12-07, `gradle --no-daemon -p android -PnodeVariant=api :app:testDebugUnitTest`, JDK 17, Gradle
8.14.3): BUILD SUCCESSFUL, 229 tests, 0 failures, 4 skipped (the `LIVE_LEZ` live checks, as designed).
`LezChunkV2Test` 16/16, `LezChunkTest` 11/11 (v1 behaviour unchanged). `:app:assembleDebug` also builds (without the
node binaries; a check build only, never installed) and the APK holds `lib/arm64-v8a/libzstd-jni-1.5.7-12.so`.
On the way: zstd-jni 1.5.7-29 failed `checkDebugAarMetadata` (needs compileSdk 37), hence 1.5.7-12; one test input
compressed to a single piece and was fixed. Here: `python3 tools/release.py check`, `tests/lez_versions_test.py`
and `tests/net04_test.py` pass.

Profile and reader always travel together on Android: `LogosApp.extractWebApp` re-copies `assets/webapp` (with
`lez04.json`) for every installed build, and the web updater is off in the app (`server.py`: no `update_loop` when
EMBEDDED). So an old APK never sees the list-form `lez_chunk`, and a new APK never reads an old profile. On
Linux/Termux the updater may deliver the new `lez04.json`, but nothing there reads `lez_chunk`.

Real v2 file (2026-12-07): CID zz3MgqSM5AzPQMtbnmETiw71PuVnGmx9U83j8AyonzxCZD1dAipc7 (program Gh1qTE…, zstd, 2 pieces,
748,544 bytes). `LiveLezSitesTest.v2ZstdFileLoadsByCidFromLez` opens it through the browser's loader from the
official testnet: `LIVE_LEZ=1 … --tests '*LiveLezSitesTest*'` on the Mini, 5/5 pass (the 4 earlier live checks too).
Its three transactions are saved in `android/app/src/test/resources/lezchunk/v2-testnet/` and
`LezChunkV2Test.realTestnetV2FileVerifiesOffline` verifies them offline. All unit tests: 231 run, 0 failures, 5 skipped
(the live checks without LIVE_LEZ).

## Still to do

1. Done: the v2 program id is in the list. A later program id goes in `lez_chunk` in `app/lez04.json` (top level AND
   the `official` preset), then `python3 tools/release.py write` and the tests.
2. A real v2 file on a phone or emulator (the JVM live check above passes): the JVM tests use the desktop zstd-jni natives; the AAR's arm64 library
   loading on Android (ART) is not proven until the CI emulator test or the phone opens a v2 file. Then the live
   check (`LIVE_LEZ=1 … --tests '*LiveLezSitesTest*'`) with a v2 name once one exists.
3. Independent review (touches verification), then merge into the app line, version bump, CI, release, install:
   the phone-release session's job.
