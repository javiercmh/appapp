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
