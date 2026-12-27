# Signing grassyOS releases

Every release APK is signed with one key that only you hold. Android
installs an update over the app only if it is signed with the same key, so:

- **If the key is lost, updates stop installing over the old app.** Nobody
  can make the same key again. Anyone with the app would have to uninstall
  it (losing its disk unless they saved it) and install a new one.
- **Keep the key and its password out of this repository.** CI gets them
  from GitHub's encrypted secrets and deletes the key file after each build.

## 1. Make the key (once, on your Mac)

`keytool` comes with Java. If `keytool -version` says Java isn't installed,
use the one inside Android Studio:
`"/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool"`.

```sh
mkdir -p ~/keys && cd ~/keys
keytool -genkeypair -v -keystore grassyos-release.p12 -alias grassyos \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=beanie & pen"
```

It asks for a password twice and never shows it, so it stays out of your
shell history. That one password protects both the file and the key.
`-validity 10000` is about 27 years; Android's guidance is at least 25.
The name after `CN=` is public: it can be read from any APK you sign.

## 2. Back it up

Keep two copies somewhere other than this Mac, for example:

- the `.p12` file as a document in your password manager, with the password
  saved beside it, and
- a second copy on an encrypted USB drive or disk image.

Don't put it in this repository or any other.

## 3. Give the key to GitHub

With the [GitHub CLI](https://cli.github.com/) signed in:

```sh
cd ~/keys
base64 -i grassyos-release.p12 | gh secret set GRASSYOS_KEYSTORE_BASE64 -R dennismysh/grassyOS
gh secret set GRASSYOS_KEYSTORE_PASSWORD -R dennismysh/grassyOS
gh secret set GRASSYOS_KEY_PASSWORD -R dennismysh/grassyOS
gh secret set GRASSYOS_KEY_ALIAS -R dennismysh/grassyOS --body grassyos
```

The first reads the file from standard input. The two password commands
open a prompt to paste into, so the password never sits in a command; paste
the same password in both. The alias isn't secret.

## What CI does

- Every build, pull requests included, checks the signing setup with a
  throwaway key it makes and deletes, and checks that a build with no key
  stays unsigned. These never touch your key.
- Pushes to `main` and tags starting with `v` also build
  `grassyOS-release-apk`, signed with your key, and print the certificate's
  SHA-256 digest in the run summary. Without the secrets (a fork, or before
  step 3) that job makes no APK and says so.
- `grassyOS-debug-apk` is still built every time. It is signed with a
  different, temporary key on each run, so it won't install over the
  release app.

## Moving from a debug build

A phone that has a debug build installed needs one uninstall before the
first signed release will install. Save the disk first with **Disk menu >
Save disk image**, install the release APK, then use **Disk menu > Open disk
image** to bring it back.

## Publishing a release

Raise `versionCode` and `versionName` in `app/build.gradle.kts` and `VERSION`
in `Kernel.kt`, write the notes in `docs/releases/v0.2.md` (named after the
tag), and merge. Then push the tag `v0.2`, or make it on GitHub's
[new release page](https://github.com/dennismysh/grassyOS/releases/new). CI
fills in the notes and adds the signed APK, or the debug APK if the secrets
are not set.
