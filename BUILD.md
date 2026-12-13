# BitLockerDroid Build Guide

<p align="center">
  <b>English</b> | <a href="BUILD_zh.md">简体中文</a>
</p>

This guide explains how to set up the development environment and build the BitLockerDroid (BitUnlocker) Android application and its native C driver components from source.

---

## 1. Prerequisites

The following development tools and SDK packages are required:

| Component | Recommended Version | Notes |
|---|---|---|
| **Operating System** | Linux (Ubuntu 20.04+ / WSL2) or macOS | Full support for Android and host-side native C builds |
| **JDK** | OpenJDK 17 | Required by Android Gradle Plugin (AGP 8.3+) |
| **Android SDK** | Platforms: `android-34`<br>Build-Tools: `35.0.0` | Matches `compileSdk = 34` / `targetSdk = 34`, and `buildToolsVersion = "35.0.0"` |
| **Android NDK** | `26.3.11579264` (NDK r26d) | Configured in `app/build.gradle.kts` |
| **CMake** | 3.22.1+ | Available via Android SDK Manager or system package manager |
| **Gradle** | 8.9 | Automatically provisioned via `./gradlew` (see `gradle/wrapper/gradle-wrapper.properties`) |

---

## 2. Environment Setup

### 2.1 Install System Dependencies (Ubuntu / Debian Example)

```bash
sudo apt update
sudo apt install -y openjdk-17-jdk git curl unzip cmake ninja-build build-essential
```

### 2.2 Configure Android SDK & Environment Variables

Export the required environment variables in `~/.bashrc` or your shell configuration:

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/opt/android-sdk
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
```

Install SDK packages and NDK using `sdkmanager`:

```bash
sdkmanager --sdk_root="$ANDROID_HOME" \
    "platforms;android-34" \
    "build-tools;35.0.0" \
    "platform-tools" \
    "cmake;3.22.1" \
    "ndk;26.3.11579264"
```

### 2.3 Configure `local.properties`

Create a `local.properties` file in the project root directory (ignored by `.gitignore`):

```properties
sdk.dir=/opt/android-sdk
ndk.dir=/opt/android-sdk/ndk/26.3.11579264
```

---

## 3. Building the Application

### 3.1 Clone the Repository

```bash
git clone https://github.com/Linoleic/BitLockerDroid.git
cd BitLockerDroid
```

### 3.2 Build Release APK

```bash
chmod +x gradlew
./gradlew :app:assembleRelease
```

When a release keystore is configured, the signed artifact is generated at:
```
app/build/outputs/apk/release/app-release.apk
```
Without a configured release keystore, Gradle does **not** silently fall back to debug signing and instead outputs an unsigned `app/build/outputs/apk/release/app-release-unsigned.apk`. For quick local installation without setting up a keystore, build the Debug APK (`./gradlew :app:assembleDebug`), or explicitly opt in to debug-signed R8 testing via:
```bash
ALLOW_DEBUG_RELEASE_SIGNING=true ./gradlew :app:assembleRelease
```

#### Signing Configuration

For each release, update `versionName` and increment `versionCode` in `app/build.gradle.kts`. The version code is explicit and does not depend on Git history.

- **No Silent Debug Fallback**: Release builds require an explicit keystore (or `ALLOW_DEBUG_RELEASE_SIGNING=true` for local testing) so CI and release builds can never accidentally publish a debug-signed APK as `app-release.apk`.
- **Custom Release Keystore Configuration**:
  1. Copy the keystore template:
     ```bash
     cp keystore.properties.example keystore.properties
     ```
  2. Edit `keystore.properties`:
     ```properties
     STORE_FILE=/path/to/your/release.jks
     STORE_PASSWORD=your_store_password
     KEY_ALIAS=your_key_alias
     KEY_PASSWORD=your_key_password
     ```
     *(Note: `*.jks`, `*.keystore`, and `keystore.properties` are ignored by `.gitignore`)*

- **CI/CD Environment Variables**:
  The build script also reads configuration directly from environment variables for automated workflows (such as GitHub Actions):

  | Variable | Description |
  |---|---|
  | `KEYSTORE_PATH` | Path to keystore file (`.jks` / `.keystore`) |
  | `KEYSTORE_PASSWORD` | Keystore password |
  | `KEY_ALIAS` | Key alias |
  | `KEY_PASSWORD` | Key password |

  In GitHub Actions, configure `RELEASE_KEYSTORE_BASE64` along with secret variables to enable fully automated signed releases.

### 3.3 Build Debug APK

```bash
./gradlew :app:assembleDebug
```

Output path: `app/build/outputs/apk/debug/app-debug.apk`.

Native libraries (`libdislocker.so`, etc.) are compiled for:
- `arm64-v8a`
- `armeabi-v7a`
- `x86_64`

> **16 KB page size**: every native CMake target sets `-Wl,-z,max-page-size=16384` explicitly. Do not rely on `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` — it is a no-op under the pinned NDK r26d. Any **new** CMake target must add that link option itself, otherwise it silently ships a 4 KB-aligned library that fails to load on 16 KB-page devices.

### 3.4 Clean Build Artifacts

```bash
./gradlew clean
```

---

## 4. Host-Side Native Tests

### 4.1 Run native regression tests

Run this command from the repository root on Linux or WSL with GCC, Python 3 and a JDK installed. The session tests use JNI headers from `JAVA_HOME` or the JDK providing `javac`.

```bash
bash native/tests/run_host_tests.sh
```

The tests use built-in cases, synthetic volume headers and simulated I/O. They need no existing disk image, Android device, or elevated permissions. Build and release CI both run the same command.

The [volume-header cases](native/tests/volume_header_cases.py) generate input bytes and compare results against fixed expectations. To test another implementation, pass its probe executable to `python3 native/tests/volume_header_cases.py <probe>`. Passing covers header validation and metadata offsets. A complete volume unlock also depends on the metadata blocks and keys.

### 4.2 Build the image verification tools

```bash
bash native/tests/build_host.sh
```

The script builds `/tmp/verify_disk` and `/tmp/verify_encrypt` and checks the verifier's exit codes with simulated input. Pass an output directory as the first argument to build elsewhere.

### 4.3 Verify an NTFS image

Pass an image file or loop device along with the volume unlock password. The host tools open it read-only.

```bash
/tmp/verify_disk /path/to/disk.img "<BitLocker-Password>"
```

The tool prints:
- Detected sector size and encryption cipher mode (e.g., `0x8002` AES-CBC, `0x8004` AES-XTS);
- FVEK resolution status and key length;
- Hex preview of the decrypted NTFS boot sector.

`verify_disk` returns 0 for a complete NTFS boot sector, 1 if opening, reading, or checking the image fails, and 2 for invalid arguments.

---

## 5. Network & Mirrors (Optional)

If accessing Google Maven or Maven Central is slow in specific network environments:

1. **Repository Mirrors**: Add mirror repositories in `settings.gradle.kts` (e.g., Aliyun mirror):
   ```kotlin
   maven { url = uri("https://maven.aliyun.com/repository/google") }
   maven { url = uri("https://maven.aliyun.com/repository/public") }
   ```
2. **Gradle Proxy Configuration**: Set proxy parameters in `gradle.properties`:
   ```properties
   org.gradle.jvmargs=-Xmx2048m -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897
   ```
