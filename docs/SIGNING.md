# GuestDroid APK signing and safe updates

## Permanent signing identity

Android only accepts an APK update when its signing certificate matches the certificate on the installed package. GuestDroid's earlier CI workflow generated a fresh debug keystore on every GitHub Actions run. Those APKs were individually valid, but successive builds did not share a signing identity and could not safely update one another.

The build now supports a persistent signing keystore:

- Local signed builds use `GUESTDROID_KEYSTORE`, `GUESTDROID_KEY_ALIAS`, `GUESTDROID_KEYSTORE_PASSWORD` and `GUESTDROID_KEY_PASSWORD`. When these are not set, the script falls back to the developer's `$HOME/.android/debug.keystore` and the standard Android debug alias/password.
- GitHub Actions uses the repository secrets listed below when a persistent keystore is configured.
- When no persistent keystore secret is configured, CI builds an **unsigned verification APK**. It checks the package and ZIP alignment, but deliberately does not publish an installable APK artifact. CI must not create or publish a newly random-signed APK.

## GitHub Actions secrets

Create one keystore, back it up securely outside the repository, and never regenerate it for routine builds. Then add these repository Actions secrets:

| Secret | Contents |
| --- | --- |
| `GUESTDROID_KEYSTORE_BASE64` | Base64 encoding of the complete keystore file |
| `GUESTDROID_KEYSTORE_PASSWORD` | Keystore password |
| `GUESTDROID_KEY_ALIAS` | Alias of the signing key in that keystore |
| `GUESTDROID_KEY_PASSWORD` | Private-key password (may be the same as the keystore password) |

Do not commit the keystore, base64 copy, or passwords. Keep at least one encrypted offline backup of the original keystore. Losing it means future signed updates cannot use that identity.

Once the secrets exist, CI signs with that exact key and publishes the stable-signed artifact. It also prints the APK certificate fingerprint so a release can be checked against the expected signer.

## Existing Build 53 installation: migration warning

Build 53 was produced by the old workflow, which generated a temporary keystore inside its runner. That private key was not retained as a repository secret or uploaded with the APK. The installed app's certificate can be inspected, but the private signing key cannot be reconstructed from the APK.

Therefore, the first APK signed with a newly created persistent key **cannot update the current Build 53 installation in place**. Android will reject the update because the certificates differ. Do not uninstall GuestDroid or install a differently signed APK until a full backup of the app's private data has been created and independently checked.

That backup must include the whole app-private `files` tree (especially `files/gd/versions/android-24-google_apis/rootfs`), as well as preferences and other app state. GuestDroid's in-app guest-data backup alone is not a substitute for this full private-data backup because the Android system image itself must also be preserved. The migration procedure must verify the archive and its contents before the old installation is removed; after installing the stable-signed APK, restore the private data and verify the Android 7 guest boots and TalkBack works.

Until that backup-and-restore migration has been tested, leave the existing Build 53 installation untouched. Do not install older Build 54/55 artifacts or any artifact produced by the former per-run signing workflow.
