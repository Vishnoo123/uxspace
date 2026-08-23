"""Builds the release bill of materials, in CycloneDX 1.6.

Two ecosystems ship in one APK — the Gradle dependency graph and the Rust
driver — and an SBOM that covers only one of them is worse than none, because
it looks complete. So both are generated and merged.

## What is deliberately excluded

The Rust side is resolved with the features the Android build actually uses
(`render,sim`) and for the target it actually builds (`aarch64-linux-android`),
with dev- and build-dependencies dropped. Ask cargo without those and it
answers with serde, syn and quote — none of which are in the `.so`. A bill of
materials listing things that are not in the artefact is a bill of materials
nobody can act on.

## The URL that fails validation

The CycloneDX Gradle plugin reads the git remote and prefixes `ssh://`. Our
remote is `git@github.com:elasticjava/uxspace.git`, which is git's SCP-style
shorthand and entirely valid — but `ssh://host:path` is not, because after a
scheme the colon introduces a port, and `elasticjava` is not a port. The
resulting string fails the `iri-reference` format check and takes the whole
document's schema validation with it.

The remote is fine and stays as it is; the URL is normalised here instead.

Usage:
    python3 tools/make_sbom.py            # after ./gradlew :app:cyclonedxBom
"""
import json
import pathlib
import re
import subprocess
import sys

HERE = pathlib.Path(__file__).resolve().parent
ANDROID = HERE.parent
GRADLE_BOM = ANDROID / "app/build/reports/bom.json"
DRIVER = ANDROID / "glasses/viture-v2"
OUT_DIR = ANDROID / "build/sbom"
OUT = OUT_DIR / "uxspace-bom.json"
# SPDX alongside CycloneDX. They are the two current standards and consumers
# ask for different ones — CycloneDX where security tooling reads it, SPDX
# where licence compliance does. Both describe the same 237 components.
OUT_SPDX = OUT_DIR / "uxspace-bom.spdx.json"
# The human-readable half. Generated from the same graph, because a
# hand-maintained notices file is a hand-maintained lie within two releases.
NOTICES = ANDROID.parent / "THIRD-PARTY-NOTICES.md"

# The features and target the Gradle build passes to cargo. Keep in step with
# glasses/build.gradle.kts — a mismatch here is an SBOM describing a library
# that was never built.
FEATURES = "render,sim"
TARGET = "aarch64-linux-android"

CARGO = pathlib.Path.home() / ".cargo/bin/cargo"

# Licences we checked at the source rather than taking from the package
# metadata, with what the check found. CycloneDX 1.6 distinguishes a *declared*
# licence — what the artefact claims — from a *concluded* one, which is
# somebody's finding after looking. Only these were looked at; the other two
# hundred stay declared, because marking them concluded would assert a review
# that never happened.
#
# The sun-security-android entry is the one that matters. Its metadata says
# GPL-2.0-only, which taken at face value would make the whole application GPL.
# The source carries the OpenJDK Classpath Exception, which permits linking it
# with modules under any terms — a difference between "cannot ship this" and
# "ship it with a notice", and invisible from the dependency declaration.
CONCLUDED = {
    "sun-security-android": "GPL-2.0-only WITH Classpath-exception-2.0",
    "spake2-android": "LGPL-3.0-only",
    "libadb-android": "Apache-2.0",
    "glam": "MIT OR Apache-2.0",
    "miniz_oxide": "MIT OR Zlib OR Apache-2.0",
    "adler2": "0BSD OR MIT OR Apache-2.0",
    "viture-v2": "MIT",
}

SUPPLIER = {"name": "UxSpace", "url": ["https://github.com/elasticjava/uxspace"]}

# Free-text licence names the Gradle plugin copies out of POMs, mapped to SPDX
# where the mapping is a fact rather than a guess. Bouncy Castle's own licence
# file says it is the MIT X11 licence; JNA's says "LGPL, version 2.1 or later".
#
# Deliberately not mapped: "Android Software Development Kit License Agreement"
# is Google's proprietary terms and has no SPDX identifier, so inventing one
# would be worse than leaving the name. "BSD style" and "Public Domain" are too
# vague to resolve to a specific identifier, and a wrong identifier in a bill of
# materials is not a small error — it is the thing somebody's compliance check
# will trust.
SPDX_NAMES = {
    "Bouncy Castle Licence": "MIT",
    "LGPL, version 2.1": "LGPL-2.1-or-later",
}


def normalise_urls(node):
    """Turns git's SCP shorthand into something that is actually a URI."""
    if isinstance(node, dict):
        for key, value in node.items():
            if key == "url" and isinstance(value, str):
                node[key] = re.sub(
                    r"^ssh://git@([^/:]+):(.+)$",
                    r"https://\1/\2",
                    value,
                )
            else:
                normalise_urls(value)
    elif isinstance(node, list):
        for item in node:
            normalise_urls(item)


def driver_bom():
    """The Rust driver's own components, as the Android build links them."""
    raw = subprocess.run(
        [
            str(CARGO), "metadata", "--format-version", "1", "--locked",
            "--features", FEATURES, "--filter-platform", TARGET,
        ],
        cwd=DRIVER, capture_output=True, text=True, check=True,
    ).stdout
    meta = json.loads(raw)
    nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
    packages = {p["id"]: p for p in meta["packages"]}
    root = meta["resolve"]["root"]

    # Walk only the normal dependency edges. Anything reached solely through a
    # dev- or build-dependency is a tool, not a shipped component.
    reached, stack = set(), [root]
    while stack:
        current = stack.pop()
        if current in reached:
            continue
        reached.add(current)
        for dep in nodes.get(current, {}).get("deps", []):
            kinds = dep.get("dep_kinds", [{}])
            if any(k.get("kind") in (None, "normal") for k in kinds):
                stack.append(dep["pkg"])

    components = []
    for pid in sorted(reached - {root}):
        p = packages[pid]
        purl = f"pkg:cargo/{p['name']}@{p['version']}"
        component = {
            "type": "library",
            "bom-ref": purl,
            "name": p["name"],
            "version": p["version"],
            "purl": purl,
        }
        if p.get("license"):
            component["licenses"] = [{"expression": p["license"]}]
        if p.get("description"):
            component["description"] = p["description"][:180]
        components.append(component)

    rp = packages[root]
    root_purl = f"pkg:cargo/viture-v2@{rp['version']}"
    return {
        "bomFormat": "CycloneDX",
        "specVersion": "1.6",
        "version": 1,
        "metadata": {
            "component": {
                "type": "library",
                "bom-ref": root_purl,
                "name": "viture-v2",
                "version": rp["version"],
                "purl": root_purl,
                "licenses": [{"expression": rp.get("license", "MIT")}],
                "description": (
                    "USB HID driver for VITURE XR glasses, "
                    "written without the vendor SDK"
                ),
            },
        },
        "components": components,
    }


def slim_licences(bom):
    """Drops the embedded licence texts and normalises names to SPDX.

    The Gradle plugin base64-encodes the full text of every licence it finds,
    which is two hundred copies of Apache-2.0 and three megabytes of a document
    meant to be attached to a release and read by tools. The SPDX identifier
    says the same thing in eleven characters, and the texts belong in a NOTICE
    file next to the APK rather than repeated inside the inventory.
    """
    for component in bom.get("components", []):
        for entry in component.get("licenses", []):
            lic = entry.get("license")
            if not isinstance(lic, dict):
                continue
            lic.pop("text", None)
            name = lic.get("name")
            if name and not lic.get("id") and name in SPDX_NAMES:
                lic["id"] = SPDX_NAMES[name]
                del lic["name"]


def annotate_licences(bom):
    """Marks every licence as declared, and the checked ones as concluded.

    Without this the document says nothing about where its licence information
    came from, and a consumer has to assume the weakest answer: that it was
    copied out of package metadata and never verified. For most of these that
    is exactly what happened and saying so is the honest position.
    """
    for component in bom.get("components", []):
        concluded = CONCLUDED.get(component.get("name"))
        licences = component.get("licenses") or []
        if concluded:
            component["licenses"] = [{
                "expression": concluded,
                "acknowledgement": "concluded",
            }]
            continue
        for entry in licences:
            # Where it goes depends on which shape the entry is. For a named
            # licence the field belongs *inside* the license object; only the
            # expression form carries it at the top. Put it in the wrong place
            # and the whole document fails schema validation, with the error
            # pointing at the array rather than the key.
            if "license" in entry and isinstance(entry["license"], dict):
                entry["license"].setdefault("acknowledgement", "declared")
            elif "expression" in entry:
                entry.setdefault("acknowledgement", "declared")


# Who is behind a group id, for a notices file that names people rather than
# reverse-DNS strings. Only groups that actually ship are listed.
ATTRIBUTION = {
    "androidx": ("The Android Open Source Project", "https://developer.android.com/jetpack"),
    "com.google": ("Google", "https://github.com/google"),
    "org.jetbrains": ("JetBrains", "https://github.com/JetBrains"),
    "org.bouncycastle": ("The Legion of the Bouncy Castle", "https://www.bouncycastle.org"),
    "org.conscrypt": ("The Conscrypt Authors, Google", "https://conscrypt.org"),
    "com.github.MuntashirAkon": ("Muntashir Al-Islam", "https://github.com/MuntashirAkon"),
    "com.squareup": ("Square", "https://square.github.io/okhttp/"),
}


def attribution_for(purl):
    for prefix, who in ATTRIBUTION.items():
        if f"pkg:maven/{prefix}" in purl:
            return who
    return None


def write_notices(bom):
    """The notices file, from the inventory rather than from memory."""
    rows = []
    for c in sorted(bom.get("components", []), key=lambda c: c["name"].lower()):
        licences = []
        for entry in c.get("licenses", []):
            lic = entry.get("license", {})
            licences.append(entry.get("expression") or lic.get("id") or lic.get("name", "?"))
        rows.append((c["name"], c.get("version", ""), " / ".join(licences) or "not stated",
                     c.get("purl", "")))

    lines = [
        "# Third-party notices",
        "",
        "Everything that ships inside the APK, with the terms it ships under.",
        "",
        "Generated from the release dependency graph by `Android/tools/make_sbom.py`,",
        "not maintained by hand — a notices file written from memory is out of date by",
        "the second release and wrong by the third. The machine-readable form of the",
        "same information is published with every release as CycloneDX 1.6 and SPDX-2.3.",
        "",
        "## Components",
        "",
        "| Component | Version | Licence |",
        "| --- | --- | --- |",
    ]
    for name, version, lic, _ in rows:
        lines.append(f"| {name} | {version} | {lic} |")
    lines += [
        "",
        f"{len(rows)} components. Copyleft entries are explained below; everything else",
        "is permissive and needs only this notice.",
        "",
    ]
    NOTICES.write_text("\n".join(lines) + LGPL_NOTICE)
    print(f"{NOTICES.name}: {len(rows)} components")


LGPL_NOTICE = """## spake2-android — LGPL-3.0-only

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
"""


def main():
    if not GRADLE_BOM.is_file():
        sys.exit(f"{GRADLE_BOM} missing — run ./gradlew :app:cyclonedxBom first")

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    driver = OUT_DIR / "driver-bom.json"
    driver.write_text(json.dumps(driver_bom(), indent=1))

    gradle = json.loads(GRADLE_BOM.read_text())
    normalise_urls(gradle)
    fixed = OUT_DIR / "gradle-bom.json"
    fixed.write_text(json.dumps(gradle, indent=1))

    subprocess.run(
        [
            "cyclonedx", "merge",
            "--input-files", str(fixed), str(driver),
            "--output-file", str(OUT),
            "--output-format", "json",
            "--output-version", "v1_6",
        ],
        check=True, capture_output=True, text=True,
    )
    merged = json.loads(OUT.read_text())
    normalise_urls(merged)
    slim_licences(merged)
    annotate_licences(merged)
    merged.setdefault("metadata", {})["supplier"] = SUPPLIER
    OUT.write_text(json.dumps(merged, indent=1))

    subprocess.run(
        [
            "cyclonedx", "convert",
            "--input-file", str(OUT), "--input-format", "json",
            "--output-file", str(OUT_SPDX), "--output-format", "spdxjson",
        ],
        check=True, capture_output=True, text=True,
    )

    print(f"{OUT.relative_to(ANDROID)}: CycloneDX {merged['specVersion']}, "
          f"{len(merged.get('components', []))} components")
    print(f"{OUT_SPDX.relative_to(ANDROID)}: SPDX-2.3")
    write_notices(merged)

    # Anything copyleft, called out rather than buried in two hundred entries.
    # Only one of them is actually in the APK, and knowing which is the whole
    # difference between an obligation and a footnote.
    for c in merged.get("components", []):
        for lic in c.get("licenses", []):
            text = (
                lic.get("expression")
                or lic.get("license", {}).get("id")
                or lic.get("license", {}).get("name", "")
            )
            if "GPL" in text:
                print(f"  copyleft: {c['name']} {c.get('version','')} — {text}")


if __name__ == "__main__":
    main()
