# Third-party notices

Everything that ships inside the APK, with the terms it ships under.

Generated from the release dependency graph by `Android/tools/make_sbom.py`,
not maintained by hand — a notices file written from memory is out of date by
the second release and wrong by the third. The machine-readable form of the
same information is published with every release as CycloneDX 1.6 and SPDX-2.3.

## Components

| Component | Version | Licence |
| --- | --- | --- |
| activity | 1.9.3 | Apache-2.0 |
| activity-ktx | 1.9.3 | Apache-2.0 |
| adler2 | 2.0.1 | 0BSD OR MIT OR Apache-2.0 |
| annotation | 1.9.1 | Apache-2.0 |
| annotation-experimental | 1.4.0 | Apache-2.0 |
| annotation-jvm | 1.9.1 | Apache-2.0 |
| annotations | 23.0.0 | Apache-2.0 |
| app | unspecified | not stated |
| bcprov-jdk15to18 | 1.81 | MIT |
| collection | 1.0.0 | Apache-2.0 |
| concurrent-futures | 1.2.0 | Apache-2.0 |
| conscrypt-android | 2.5.3 | Apache-2.0 |
| core | 1.13.1 | Apache-2.0 |
| core-common | 2.2.0 | Apache-2.0 |
| core-ktx | 1.13.1 | Apache-2.0 |
| core-runtime | 2.2.0 | Apache-2.0 |
| exifinterface | 1.3.6 | Apache-2.0 |
| failureaccess | 1.0.2 | Apache-2.0 |
| glam | 0.33.5 | MIT OR Apache-2.0 |
| glasses | unspecified | not stated |
| guava | 33.3.1-android | Apache-2.0 |
| interpolator | 1.0.0 | Apache-2.0 |
| kotlin-stdlib | 2.2.10 | Apache-2.0 |
| kotlinx-coroutines-android | 1.10.2 | Apache-2.0 |
| kotlinx-coroutines-bom | 1.10.2 | Apache-2.0 |
| kotlinx-coroutines-core | 1.10.2 | Apache-2.0 |
| kotlinx-coroutines-core-jvm | 1.10.2 | Apache-2.0 |
| libadb-android | 3.1.1 | Apache-2.0 |
| lifecycle-common | 2.8.7 | Apache-2.0 |
| lifecycle-common-jvm | 2.8.7 | Apache-2.0 |
| lifecycle-livedata-core | 2.8.7 | Apache-2.0 |
| lifecycle-runtime | 2.8.7 | Apache-2.0 |
| lifecycle-runtime-android | 2.8.7 | Apache-2.0 |
| lifecycle-runtime-ktx | 2.8.7 | Apache-2.0 |
| lifecycle-runtime-ktx-android | 2.8.7 | Apache-2.0 |
| lifecycle-viewmodel | 2.8.7 | Apache-2.0 |
| lifecycle-viewmodel-android | 2.8.7 | Apache-2.0 |
| lifecycle-viewmodel-ktx | 2.8.7 | Apache-2.0 |
| lifecycle-viewmodel-savedstate | 2.8.7 | Apache-2.0 |
| listenablefuture | 9999.0-empty-to-avoid-conflict-with-guava | Apache-2.0 |
| media3-common | 1.11.0 | Apache-2.0 |
| media3-container | 1.11.0 | Apache-2.0 |
| media3-database | 1.11.0 | Apache-2.0 |
| media3-datasource | 1.11.0 | Apache-2.0 |
| media3-decoder | 1.11.0 | Apache-2.0 |
| media3-exoplayer | 1.11.0 | Apache-2.0 |
| media3-exoplayer-dash | 1.11.0 | Apache-2.0 |
| media3-exoplayer-hls | 1.11.0 | Apache-2.0 |
| media3-extractor | 1.11.0 | Apache-2.0 |
| miniz_oxide | 0.9.1 | MIT OR Zlib OR Apache-2.0 |
| profileinstaller | 1.3.1 | Apache-2.0 |
| savedstate | 1.2.1 | Apache-2.0 |
| savedstate-ktx | 1.2.1 | Apache-2.0 |
| spake2-android | 2.2.1 | LGPL-3.0-only |
| spatial | unspecified | not stated |
| startup-runtime | 1.1.1 | Apache-2.0 |
| sun-security-android | 1.1 | GPL-2.0-only WITH Classpath-exception-2.0 |
| tracing | 1.0.0 | Apache-2.0 |
| versionedparcelable | 1.1.1 | Apache-2.0 |
| viewbinding | 9.1.0 | Apache-2.0 |
| viture-v2 | 0.1.0 | MIT |

61 components. Copyleft entries are explained below; everything else
is permissive and needs only this notice.
## spake2-android — LGPL-3.0-only

`spake2-android` is licensed under the GNU Lesser General Public License,
version 3, and ships inside the APK as `lib/<abi>/libspake2.so`.

It arrives as a dependency of libadb-android and performs the SPAKE2
password-authenticated key exchange that Android's wireless-debugging pairing
is built on — the six-digit pairing code *is* the password in that exchange.
There is no pairing without it, and therefore no privileged helper and no app.

In accordance with the LGPL:

- **Source.** https://github.com/MuntashirAkon/spake2-java
- **Licence text.** https://www.gnu.org/licenses/lgpl-3.0.html
- **Replaceable.** It is linked as a separate shared object rather than
  statically, so it can be substituted with a modified build — the mechanism
  LGPL-3.0 section 4(d)(0) provides for.

Nothing about this restricts use or redistribution of UxSpace itself.

## sun-security-android — GPL-2.0 with Classpath Exception

Declared as GPL-2.0-only, which read literally would place the whole
application under the GPL. Its source carries the OpenJDK **Classpath
Exception**, which explicitly permits linking with independent modules under
any terms:

> As a special exception, the copyright holders of this library give you
> permission to link this library with independent modules to produce an
> executable, regardless of the license terms of these independent modules.

- **Source.** https://github.com/MuntashirAkon/sun-security-android

This distinction is not visible from the dependency declaration and matters
enough to state plainly.

## libadb-android

Dual licensed under GPL-3.0-or-later **or** Apache-2.0. Used here under
Apache-2.0.

- **Source.** https://github.com/MuntashirAkon/libadb-android
