# Vendored: lc3-kotlin

- Source: `android/lc3-kotlin/` in the official Muse Gadget SDK
  (facebookincubator/muse-gadget-sdk), copied 2026-12-12 from the local
  clone at `~/workspace/atom-gadget/muse-gadget-sdk`.
- Contents: the Kotlin sources under `src/com/musegadgets/lc3/`
  (package `com.musegadgets.lc3`, unmodified), plus the upstream
  `LICENSE` and `NOTICE`.
- License: Apache License 2.0. lc3-kotlin is Meta's Kotlin translation
  of Google's liblc3 v1.1.3 (see NOTICE for provenance).
- Why vendored: the manual build (`app/build-manual.sh`) compiles an
  explicit file list with kotlinc; keeping the sources in-tree makes the
  build self-contained (no SDK clone needed) and the exact codec code
  reviewable. 16 kHz mono only, which matches the gadget protocol's
  default LC3 format (10 ms frames, 40 B).
- Update procedure: re-copy the `.kt` files, `LICENSE`, and `NOTICE`
  from a newer SDK clone, then run `app/test-lc3.sh`.
