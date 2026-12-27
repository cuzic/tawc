# Licensing

## Position

TAWC's own source is **MIT** (`LICENSE`), and so is the distributed APK.

Upstream TAWC ships termux's extra-keys row (ESC/TAB/CTRL/arrows above
the IME), compiled from `termux-shared`, which is GPLv3-only; that made
upstream's APK GPLv3. Saya left the row out (2026-12) so the app stays
MIT: the in-app terminal still works, without on-screen modifier keys.
termux-app's Apache-2.0 exception covers `terminal-emulator` and
`terminal-view`, the only termux modules built. Adding anything from
`termux-shared` back would make the APK GPLv3 again.

## What is *not* in the release APK

`proot` is **GPLv2-only**, which is genuinely incompatible with GPLv3.
It stays out of release builds by construction — proot is a debug-only
install method, so `lib/arm64-v8a/` in a release APK contains
`libtawcroot.so` and no proot. If proot ever became release-supported,
this incompatibility would have to be resolved first.

libhybris ships a mixed license set (Apache-2.0, BSD variants, ISC, MIT,
LGPLv2.1, GPL3). LGPLv2.1 §3 permits use under GPLv2-or-later, so it
is fine to ship
from an MIT app (keep its notice; it's dynamically loaded). Its
`LICENSE.GPL3` covers only `utils/load_sym_files.py`, a gdb helper that
isn't built or shipped.

Everything else that ships — 148 compositor crates, the Xwayland stack,
121 Maven artifacts — is permissive (MIT/Apache-2.0/BSD/ISC/0BSD/Zlib),
plus one MPL-2.0 crate (`freedesktop-desktop-entry`, weak per-file
copyleft) and FreeType under the FTL. The crate count
jumped with `resvg` (launcher SVG icons): 29 crates, all
MIT/Apache-2.0/BSD/Zlib. Recent `resvg` is `MIT OR Apache-2.0`; releases
before 0.45 were MPL-2.0, so check the license again on a version bump.
Remote access (`remote/`, [remote-access.md](remote-access.md)) added
~100 more (russh, rustls/ring, tokio-tungstenite, …), also permissive:
`ring` is `Apache-2.0 AND ISC`, `webpki-roots` (Mozilla's CA list) is
`CDLA-Permissive-2.0`. It also compiles in RFC 1751's dictionary (ids and secrets),
`licenses/rfc1751.txt`. Its `sftp-server` is OpenSSH (BSD-style
`LICENCE`, from `deps/openssh-portable`).

## How the obligations are met

| Obligation | Where |
|---|---|
| Convey TAWC's MIT notice | `LICENSE`, and in-app under Settings > About |
| Retain permissive notices in binary distributions | in-app licenses screen |

The in-app screens are `LicensesActivity` (an index of license
families) and `LicenseSectionActivity` (one family's components and
texts), backed by the checked-in asset
`app/src/main/assets/licenses.json`. That file is generated — see
[building.md](building.md) "Third-party license text" for how to
regenerate it and what it reads.

## When adding a dependency

Re-run `scripts/gen-third-party-licenses.sh` and commit the regenerated
asset. The script errors out on a Maven coordinate with no entry in its
`GRADLE_LICENSES` table, and on a vendored checkout with no license
file, so an unclassified dependency fails the regeneration instead of
quietly vanishing from the attribution list.

Watch for anything **GPL**, **AGPL**, or proprietary: GPL or AGPL code
would put the whole APK under those terms, and would need resolving
before shipping rather than after.
