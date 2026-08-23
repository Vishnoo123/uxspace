# Releasing

One command, once the signing key is in place:

```sh
./gradlew :app:assembleRelease
```

The result is `app/build/outputs/apk/release/app-release.apk`, signed and
shrunk: around 24 MB against 29 MB unsigned.

## The signing key

A signing key is an identity rather than a build input: whoever holds it can
publish an update that every existing installation will accept without warning.
So it does not live in this repository, and losing it means never being able to
update an installed copy again, the only remedy is a new application id and
asking everyone to uninstall and reinstall.

The build looks for its credentials in three places, in order:

1. `$UXSPACE_KEYSTORE_PROPERTIES`
2. `~/.android/keys/uxspace-keystore.properties`
3. `keystore.properties` beside the root build file

The file holds four lines:

```properties
storeFile=/absolute/path/to/uxspace-release.jks
storePassword=…
keyAlias=uxspace
keyPassword=…
```

With none of them present the release build still assembles, it produces an
unsigned APK and warns. That is deliberate: failing would mean nobody can
compile this without first being handed a credential, which is a poor trade for
a check that only matters at the moment of publishing.

To make a key:

```sh
keytool -genkeypair -v -keystore uxspace-release.jks -alias uxspace \
        -keyalg RSA -keysize 4096 -validity 10000
```

**Back it up somewhere that is not this machine.** Both the `.jks` and its
passwords.

## Why not Google Play

UxSpace reaches its privileged helper by bootstrapping a shell-uid process over
wireless debugging, which is how Shizuku works and is against Play's developer
policy. Distribution is therefore a signed APK, a GitHub release, F-Droid, or
handing someone the file.

That is a policy limit rather than a technical one. Nothing about the app needs
changing to satisfy it, and nothing can be changed to satisfy Play while the
helper exists.

## Before tagging

- `./gradlew test`, the driver's ABI constants are checked against the Rust
  source, so a renumbered enum fails here rather than on someone's face.
- Install the *release* APK and start it once. Shrinking is on, and the keep
  rules in `app/proguard-rules.pro` are the only thing standing between R8 and
  the JNI and AIDL entry points it cannot see. When those are wrong the build
  compiles, installs, starts, and then cannot find a method that is right
  there.
- Raise `versionCode` **and** `versionName` together.

## A signed build is not a tested one

Installing a release APK over a debug one fails: they carry different
signatures, so the debug build has to be uninstalled first, and that takes the
app's stored settings with it. Which means the first launch after installing a
release lands in `NEEDS_PAIRING` and the wireless-debugging pairing has to be
done again. Worth knowing before doing it on the machine you were about to
demonstrate on.

## Bill of materials

Two standards, one command, generated from the resolved dependency graphs
rather than from a list anyone maintains by hand:

```sh
./gradlew :app:cyclonedxBom
python3 tools/make_sbom.py
```

Produces `build/sbom/uxspace-bom.json` (CycloneDX 1.6, ECMA-424) and
`build/sbom/uxspace-bom.spdx.json` (SPDX-2.3), covering 237 components across
both the Gradle graph and the Rust driver. Publish both with the APK, the EU
Cyber Resilience Act expects an SBOM with a distributed product, and the two
formats are asked for by different consumers.

The script does three things that are not obvious:

- **Resolves the Rust side the way the build does**: `--features render,sim`
  for `aarch64-linux-android`, normal dependencies only. Ask cargo without
  those and it answers with serde, syn and quote, none of which are in the
  `.so`.
- **Repairs a URL** the CycloneDX Gradle plugin generates. It prefixes `ssh://`
  onto the git remote, and `git@github.com:owner/repo.git` is git's SCP
  shorthand: valid for git, invalid as a URI, and it fails schema validation
  for the whole document.
- **Marks checked licences as concluded.** Seven were verified at the source;
  the rest stay *declared*, because saying otherwise would claim a review of
  two hundred components that did not happen.

Verify with the official schema:

```sh
cyclonedx validate --input-file build/sbom/uxspace-bom.json \
                   --input-format json --input-version v1_6 --fail-on-errors
```

`sbomqs score` grades these a D, largely on `comp_with_licenses`, which it
reports as zero even for a hand-written, spec-perfect document containing
nothing but licence expressions. The schema validation is the authoritative
check; 224 of 237 components carry a licence.

## One dependency with an obligation

`spake2-android` is LGPL-3.0-only and is in the APK as `libspake2.so`. It
arrives through libadb-android and performs the SPAKE2 password-authenticated
key exchange that the six-digit pairing code *is*: there is no pairing without
it, and therefore no privileged helper and no app.

It does not prevent distribution, including commercially. What it requires:

- Say it is used and under which licence, the settings screen does.
- Point at its source: `github.com/MuntashirAkon/spake2-java`.
- Include the LGPL-3.0 text with the distribution.
- Leave it replaceable. It already is: a separate `.so` rather than statically
  linked, which is exactly the mechanism LGPL-3.0 §4(d)(0) contemplates.

Everything else in the APK is permissive.
