# BitLockerDroid 源码构建指南

<p align="center">
  <a href="BUILD.md">English</a> | <b>简体中文</b>
</p>

本文档介绍如何配置编译环境并从源码构建 BitLockerDroid (BitUnlocker) Android 应用程序及其底层原生 C 驱动组件。

---

## 1. 构建前置要求

编译需要安装以下核心开发工具与环境组件：

| 组件 | 推荐版本 | 说明 |
|---|---|---|
| **操作系统** | Linux (Ubuntu 20.04+ / WSL2) 或 macOS | 提供完整的 Android 与宿主机 C 原生构建支持 |
| **JDK** | OpenJDK 17 | Android Gradle 插件 (AGP 8.3+) 强制要求 |
| **Android SDK** | Platforms: `android-34`<br>Build-Tools: `35.0.0` | 对应工程 `compileSdk = 34` / `targetSdk = 34` 与 `buildToolsVersion = "35.0.0"` |
| **Android NDK** | `26.3.11579264` (NDK r26d) | 与 `app/build.gradle.kts` 内配置一致 |
| **CMake** | 3.22.1+ | 可通过 Android SDK Manager 或系统包管理器获取 |
| **Gradle** | 8.9 | 由项目根目录的 `./gradlew` 自动拉取和分发（见 `gradle/wrapper/gradle-wrapper.properties`） |

---

## 2. 环境搭建与配置

### 2.1 安装系统依赖包 (以 Ubuntu / Debian 为例)

```bash
sudo apt update
sudo apt install -y openjdk-17-jdk git curl unzip cmake ninja-build build-essential
```

### 2.2 配置 Android SDK 与环境变量

在 `~/.bashrc` 或当前 Shell 配置文件中导出环境变量：

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/opt/android-sdk
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
```

通过 `sdkmanager` 安装必要构建包与 NDK：

```bash
sdkmanager --sdk_root="$ANDROID_HOME" \
    "platforms;android-34" \
    "build-tools;35.0.0" \
    "platform-tools" \
    "cmake;3.22.1" \
    "ndk;26.3.11579264"
```

### 2.3 配置 `local.properties`

在项目根目录下创建 `local.properties` 文件（已加入 `.gitignore`，避免提交个人绝对路径）：

```properties
sdk.dir=/opt/android-sdk
ndk.dir=/opt/android-sdk/ndk/26.3.11579264
```

---

## 3. 源码获取与编译

### 3.1 获取源码

```bash
git clone https://github.com/Linoleic/BitLockerDroid.git
cd BitLockerDroid
```

### 3.2 编译 Release APK (推荐正式分发使用)

```bash
chmod +x gradlew
./gradlew :app:assembleRelease
```

配置了正式签名密钥库后，签名产物位于：
```
app/build/outputs/apk/release/app-release.apk
```
若未配置正式密钥库，Gradle **不会**静默回退到 Debug 签名，而是生成未签名的 `app/build/outputs/apk/release/app-release-unsigned.apk`。本地开发调试可直接运行 `./gradlew :app:assembleDebug`，或显式传入环境变量进行带 Debug 签名的本地 R8 测试：
```bash
ALLOW_DEBUG_RELEASE_SIGNING=true ./gradlew :app:assembleRelease
```

#### 签名机制说明

每次发版时，在 `app/build.gradle.kts` 中更新 `versionName` 并递增 `versionCode`；版本代码显式维护，不依赖 Git 历史。

- **禁止静默回退 Debug 签名**：正式 Release 构建必须显式配置签名密钥（或仅在本地测试时手动指定 `ALLOW_DEBUG_RELEASE_SIGNING=true`），防止 CI 或发版流程误将 Debug 签名包当作正式 `app-release.apk` 分发。
- **正式发布签名配置**：
  1. 复制签名模板：
     ```bash
     cp keystore.properties.example keystore.properties
     ```
  2. 修改 `keystore.properties`：
     ```properties
     STORE_FILE=/path/to/your/release.jks
     STORE_PASSWORD=your_store_password
     KEY_ALIAS=your_key_alias
     KEY_PASSWORD=your_key_password
     ```
     *(注：`*.jks`、`*.keystore` 与 `keystore.properties` 均已加入 `.gitignore`)*

- **环境变量与 CI/CD 配置**：
  构建脚本支持直接读取环境变量，便于集成至自动化流水线（如 GitHub Actions）：

  | 环境变量 | 说明 |
  |---|---|
  | `KEYSTORE_PATH` | 密钥库文件（`.jks` / `.keystore`）路径 |
  | `KEYSTORE_PASSWORD` | 密钥库保护密码 |
  | `KEY_ALIAS` | 密钥别名 |
  | `KEY_PASSWORD` | 密钥密码 |

  在 GitHub Actions 中，可通过配置 Secret `RELEASE_KEYSTORE_BASE64`（Base64 编码的秘钥文件）与密码 Secrets 实现全自动签名发布。

### 3.3 编译 Debug APK

```bash
./gradlew :app:assembleDebug
```

输出产物位于：`app/build/outputs/apk/debug/app-debug.apk`。

包含以下架构的原生动态库（`libdislocker.so` 等）：
- `arm64-v8a`
- `armeabi-v7a`
- `x86_64`

> **16 KB 页面**：每个原生 CMake 目标都显式设置了 `-Wl,-z,max-page-size=16384`。不要依赖 `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`——它在锁定的 NDK r26d 下并不生效。**新增** CMake 目标必须自行加上该链接选项，否则会静默产出 4 KB 对齐的动态库，在 16 KB 页设备上无法加载。

### 3.4 清理构建缓存

```bash
./gradlew clean
```

---

## 4. 宿主机原生测试

### 4.1 运行原生回归测试

在安装了 GCC、Python 3 和 JDK 的 Linux 或 WSL 中，从仓库根目录运行以下命令。会话测试从 `JAVA_HOME` 或 `javac` 所属的 JDK 获取 JNI 头文件。

```bash
bash native/tests/run_host_tests.sh
```

测试使用内置样本、合成卷头和模拟 I/O，无需预先准备镜像、连接安卓设备或取得管理员权限。普通构建和发布 CI 都运行同一条命令。

[卷头用例](native/tests/volume_header_cases.py) 生成输入字节，并用固定的期望值检查解析结果。可将其他实现的探针传给 `python3 native/tests/volume_header_cases.py <probe>` 运行同一组用例。通过表示卷头检查和元数据位置符合预期。完整解锁还取决于元数据块与密钥。

### 4.2 编译镜像验证工具

```bash
bash native/tests/build_host.sh
```

脚本会生成 `/tmp/verify_disk` 和 `/tmp/verify_encrypt`，并用模拟输入核对验证器的退出码。可以用第一个参数指定其他输出目录。

### 4.3 验证 NTFS 镜像

传入镜像文件或 loop 设备节点及其解锁密码。宿主工具以只读方式打开。

```bash
/tmp/verify_disk /path/to/disk.img "<BitLocker-Password>"
```

该工具将输出：
- 探测到的扇区尺寸与加密算法模式（如 `0x8002` AES-CBC、`0x8004` AES-XTS）；
- FVEK 密钥解析状态与长度；
- 解密后的 NTFS 引导扇区十六进制预览。

`verify_disk` 成功读取并校验 NTFS 引导扇区时退出码为 0。打开、读取或校验失败时为 1，参数错误时为 2。

---

## 5. 国内镜像与网络加速配置

若在特定网络环境下访问 Google Maven 或 Maven Central 较慢，可做如下优化：

1. **仓库镜像**：在 `settings.gradle.kts` 中添加镜像源（如阿里云镜像）：
   ```kotlin
   maven { url = uri("https://maven.aliyun.com/repository/google") }
   maven { url = uri("https://maven.aliyun.com/repository/public") }
   ```
2. **Gradle 代理配置**：在 `gradle.properties` 中设置代理：
   ```properties
   org.gradle.jvmargs=-Xmx2048m -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897
   ```
