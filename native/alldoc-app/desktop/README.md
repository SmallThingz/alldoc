# Linux desktop package

Build with `cargo build --locked --profile desktop-release --features desktop-qt
--bin alldoc-desktop`. This does not enable Qt in the terminal-only build.
The build also needs Qt Widgets development headers and a working `Qt6Widgets`
pkg-config descriptor. If using a private runtime, provide its build-only
unversioned `libQt6{Core,Gui,Widgets}.so` aliases and linker search path
(`LIBRARY_PATH` or the descriptor's `-L`). Do not add those aliases to the
runtime package's fixed inventory. The recorded qualification used 6.8.2 public
headers and the pinned 6.9.3 runtime; it is not an identical-version SDK claim.

`package.py` creates an **internal qualification bundle**, not an approved
distribution. Pass the actual Cargo binary and its qualified artifact SHA-256,
the already verified Qt runtime root,
the matching application repository (for LICENSE/NOTICE), and a new output path.
It has no network or provisioning step. Runtime bytes must match
`runtime-inputs.json`; the upstream wheel SHA identifies their recorded origin.
The wheel itself, Python bindings and Shiboken are not shipped.

Extract the archive and run `alldoc-desktop/run [--open FILE]...`. Paths remain
relative to the caller. The launcher verifies its package before starting,
selects private Qt libraries/plugins and preserves display/session settings.
Integrity checks prevent accidental mixed or incomplete installations; the
package's writable checksum file is not a security or signature boundary.
Extract into a fresh directory; loader/plugin extras are refused. Installation
paths may contain spaces, but not `:`, `;` or `$` (loader separators/tokens).

Requirements: x86-64 Linux with compatible glibc/libstdc++, X11 or Xwayland,
the XCB/xkbcommon, GL/EGL, fontconfig/FreeType and DBus system dependencies of
the selected Qt build, usable fonts, and a desktop accessibility bus for AT-SPI.
No native Wayland plugin is included. External IME support, portable system
dependency installation and other distributions require their own acceptance.

## Distribution gates

Do not redistribute this bundle until the source-license conflict documented
in the application's NOTICE is resolved and the actual Qt/ICU copyright,
third-party notices and corresponding-source obligations are satisfied for
these exact binaries. Wheel metadata and a runtime version are not that proof.
Source publication or passing desktop tests does not clear these gates or the
separate Android, visual-parity and performance requirements.
