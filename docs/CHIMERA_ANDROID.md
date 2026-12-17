# Android runtime parity

App² Stable, GitHub chimeras, and store chimeras use the Android runtime from the same
App² checkout. A chimera gives the bundled web app its own Android application ID and
its own Android permission settings. The GitHub flavor includes the chimera updater.
Store builds receive updates from their distributor.

From the App² repository, generate the Starter Demo bundle and build both debug variants:

```sh
./gradlew :chimera-android:assembleGithubDebug :chimera-android:assembleStoreDebug
python3 scripts/check-chimera-artifacts.py
```

The artifact check reads the merged permissions and inspects the APK bytecode for the
Chimera updater. The repository's Checks workflow also runs the same instrumented
Starter Demo test against App² Stable and both flavors. It exercises workspace storage,
notification delivery, AI with a fake provider, Android sharing, and the Save as picker.

The [vision plan](VISION_PLAN.md) tracks release packaging, signing and distribution.

## Build a subapp

Run the builder from the App² checkout. It validates the subapp's `chimera.json` against
[the schema](../chimera/schema/chimera.schema.json). The subapp manifest supplies the
runtime compatibility minimum, file inventory, publisher and GitHub source. Release
packages replace mutable files with the declared `app2Update.seedDefaults`.

```sh
./chimera/chimera validate ../lingomage --platform android
./chimera/chimera build ../lingomage --platform android --flavor github
./chimera/chimera build ../lingomage --platform android --flavor store
./chimera/chimera build ../lingomage --platform android --flavor github --dev --dev-build 42
```

Debug builds produce installable APKs. Add `--release --app2-revision SHA --subapp-revision SHA`
with two clean checkouts at those exact commits to produce the signed release APK or store
AAB. Use a tested Stable commit for Stable builds and a tested Dev commit for Dev builds.
A release also needs signing variables matching the prefix in `chimera.json`, with the
suffixes `STORE_FILE`, `STORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`. The build reads
`CHIMERA_SIGNING_` variables first when supplied, so CI can use different keys for GitHub
and store distribution. Use the existing signing identity for an already released app.
Every package carries a JSON receipt alongside the artifact with both commit SHAs and
the artifact SHA-256. Use `--output` to choose a destination.

## Release from a subapp repository

Call [the reusable release workflow](../.github/workflows/chimera.yml) from a tag workflow
in the subapp repository. Pin the caller's `uses` ref to a reviewed App² workflow commit
and pass a tested runtime SHA for each track. Configure base64-encoded keystores and their
passwords as repository secrets.

```yaml
name: Android Chimera release
on:
  push:
    tags: ['v*', 'chimera-dev-*']
permissions:
  contents: write
jobs:
  chimera:
    uses: javiercmh/appapp/.github/workflows/chimera.yml@APP2_WORKFLOW_COMMIT
    with:
      app2-revision: ${{ startsWith(github.ref_name, 'chimera-dev-') && vars.APP2_DEV_SHA || vars.APP2_STABLE_SHA }}
      subapp-revision: ${{ github.sha }}
    secrets:
      github-keystore: ${{ startsWith(github.ref_name, 'chimera-dev-') && secrets.CHIMERA_DEV_KEYSTORE || secrets.CHIMERA_GITHUB_KEYSTORE }}
      github-store-password: ${{ startsWith(github.ref_name, 'chimera-dev-') && secrets.CHIMERA_DEV_STORE_PASSWORD || secrets.CHIMERA_GITHUB_STORE_PASSWORD }}
      github-key-alias: ${{ startsWith(github.ref_name, 'chimera-dev-') && secrets.CHIMERA_DEV_KEY_ALIAS || secrets.CHIMERA_GITHUB_KEY_ALIAS }}
      github-key-password: ${{ startsWith(github.ref_name, 'chimera-dev-') && secrets.CHIMERA_DEV_KEY_PASSWORD || secrets.CHIMERA_GITHUB_KEY_PASSWORD }}
      store-keystore: ${{ secrets.CHIMERA_STORE_KEYSTORE }}
      store-store-password: ${{ secrets.CHIMERA_STORE_STORE_PASSWORD }}
      store-key-alias: ${{ secrets.CHIMERA_STORE_KEY_ALIAS }}
      store-key-password: ${{ secrets.CHIMERA_STORE_KEY_PASSWORD }}
```

A `vX.Y.Z` tag publishes the GitHub APK and store AAB as release assets. A
`chimera-dev-N` tag publishes the Dev APK as a prerelease. The GitHub variant reviews
content updates in the subapp when it uses the update bridge. The native update sheet
is available as a fallback. Content updates follow the installed repository and track.
A publisher or repository change requires installing a signed app update through
Android's package installer. The store variant leaves out both update paths.

The standalone repository still hosts iOS tooling until the iOS move in step 7.
