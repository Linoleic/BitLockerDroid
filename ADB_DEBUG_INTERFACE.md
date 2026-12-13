# BitLockerDroid ADB 调试与自动化测试接口指南

## Debug 和 Release 共用的命令工具

安装包含 `bld` 的构建后，可直接使用 APK 内置客户端，也可以在电脑上使用 Python 3 和 ADB。Debug 与 Release 都默认关闭命令访问。进入「设置 → 高级选项 → ADB 命令访问」，选择设备与允许的操作后点击「启用访问」。再次点击「ADB 命令访问」可查看已选权限、保存更改或撤销授权。修改权限后请重新发起未完成的命令。Release 在同一界面显示警告。启用无需锁屏验证。授权持续到手动关闭、USB 存储连接变化、访问模式切换或应用进程重启。

### APK 内置客户端 bld

在电脑上执行 `adb shell`，进入设备 Shell 后粘贴下方函数。函数只在当前 Shell 会话内有效，每次调用都会重新查找已安装的 APK，无需安装 Python、修改系统 PATH 或复制可执行文件。已发布的 v1.3.0 不含此入口。

```sh
bld() {
    local apk
    apk=$(pm path com.bitlockerdroid | sed -n 's|^package:\(/.*/base\.apk\)$|\1|p')
    [ -r "$apk" ] || return 1
    CLASSPATH="$apk" /system/bin/app_process /system/bin com.bitlockerdroid.cli.Bld "$@"
}
bld help
bld status
bld volume list
```

只执行一条命令时也可在设备 Shell 中读取 APK 随附的[启动脚本](app/src/main/assets/bld)，例如：

```sh
unzip -p "$(pm path com.bitlockerdroid | head -n 1 | cut -d: -f2)" assets/bld | sh -s -- status
```

命令参数与下面的 Python 客户端基本一致。设备端直接向标准输出写 JSON，`log export` 输出纯文本。导出到文件用 Shell 重定向，文件保存在执行重定向的设备上。检查退出码后再使用输出。成功返回 0，调用失败返回 1，参数错误返回 2。设备端不接受 Python 的 `--serial` 和 `--output`。请使用列表中的完整 ID，并为含特殊字符的 ID 加引号。

```sh
bld config get
bld bench crypto --rounds 1048576
bld bench run '<VOLUME_ID>' --profile quick
bld bench status
bld bench export '<JOB_ID>' > /data/local/tmp/benchmark.json
```

`bld` 在调用者身份下运行，通过系统 `content call` 请求应用执行操作。仅接受 Shell 或 Root UID，普通终端应用不会因运行同一入口而获得授权。基础信息可用 `status` 或 `version` 查看，其他命令仍受应用授权控制。厂商系统若限制 `app_process` 加载 APK，仍可使用下方电脑端客户端。

### 配置与密钥拉伸

| 命令 | 作用 |
| --- | --- |
| `config get [mode\|hardware-aes\|hardware-sha]` | 查询当前模式或实际生效的硬件加速状态 |
| `config set mode root` / `config set mode non-root` | 模式变化时关闭卷、重启应用并撤销授权。同模式不重启 |
| `config set hardware-aes on` / `off` | 为当前应用进程切换 AES 加速 |
| `config set hardware-sha on` / `off` | 为当前应用进程切换 SHA-256 加速 |
| `bench crypto [--rounds N]` | 运行 BitLocker 密钥拉伸测试，允许 1～1,048,576 轮，默认 1,048,576 |

`config set` 需要勾选「修改应用设置或切换访问模式」。硬件设置影响当前应用进程的所有卷，应用重启后恢复默认加速。切换模式前结束测速和文件操作，确认只有目标存储设备连接。切换模式不会主动弹盘。若收到重启响应，重新授权后再执行其他操作。

### 电脑端 Python 客户端

[`tools/bld_cli.py`](tools/bld_cli.py) 可以选择 ADB 设备，直接将导出结果保存到电脑。旧入口 `tools/bitlockerdroid.py` 仍可使用。多卷和双模式实验见[性能评估规范](perf_eval.md)。

```bash
python tools/bld_cli.py status
python tools/bld_cli.py auth status
python tools/bld_cli.py doctor
python tools/bld_cli.py config get
python tools/bld_cli.py bench crypto
python tools/bld_cli.py log export --output diagnostic.txt
python tools/bld_cli.py device list
python tools/bld_cli.py device info '<DEVICE_ID>'
python tools/bld_cli.py device scan
python tools/bld_cli.py volume list
python tools/bld_cli.py volume info '<VOLUME_ID>'
python tools/bld_cli.py volume unlock '<VOLUME_ID>'
python tools/bld_cli.py bench run '<VOLUME_ID>' --samples 3
python tools/bld_cli.py bench run '<VOLUME_ID>' --profile standard --warmup 3 --samples 10 --seed 42
python tools/bld_cli.py bench status
python tools/bld_cli.py bench cancel '<JOB_ID>'
python tools/bld_cli.py bench export '<JOB_ID>' --output benchmark.json
python tools/bld_cli.py volume close '<VOLUME_ID>'
python tools/bld_cli.py device eject '<DEVICE_ID>'
```

ID 取自列表返回结果。解锁请求返回 `waiting_for_user` 时，在平板上打开应用确认。测速默认只读并保留页缓存，写入测速需要在平板授权后加 `--write`。测速启动超时后可用 `bench status` 查询当前会话最近的任务。取消测速后，用 `bench status '<JOB_ID>'` 等待任务结束，再关闭卷或弹出设备。整盘弹出应以 `safe_to_remove: true` 为准。

### 测速任务参数

`bench run` 每次启动一个任务。以下参数适用于 `status` 返回 `benchmark_version` 为 2 的应用。

| 参数 | 作用 |
| --- | --- |
| `--profile quick` | 默认预设，预热 1 轮，正式采样 3 轮 |
| `--profile standard` | 标准预设，预热 3 轮，正式采样 10 轮 |
| `--warmup` | 覆盖预热轮数，允许 0～8 |
| `--samples` | 覆盖正式轮数，允许 1～30，不含预热 |
| `--seed` | 控制读取窗口和随机访问序列，允许 0～2147483647，默认 42 |
| `--write` | 增加临时文件写入及回读校验，需写入测速授权和可写卷 |

任务成功后用 `bench export` 导出 JSON。第二版导出格式（`schema_version: 2`）保留原来的 `rounds` 字段，增加仅汇总正式轮次的 `summary`。两者均在 `measurements` 下按项目记录 `bytes`、`elapsed_ns` 和已计入总耗时的 `sync_ns`。随机项目另含 `operations` 和 `latency_ns` 分位数，不导出每次操作的原始延迟。

预热轮带有 `warmup: true` 标记，汇总正式成绩时应排除。不同预设的读写量、随机访问范围及统计方法见[性能评估规范](perf_eval.md)。设置 `--warmup 0` 只跳过预热，系统页缓存仍保留。

连接 v1.3.0 时可继续使用 `--samples` 和 `--write`。显式指定 `--profile`、`--warmup` 或 `--seed` 时，工具先检查测速引擎版本，避免旧应用忽略新参数后按旧规则启动任务。

旧方法 `run_benchmark` 每次执行一轮快速预设，不自动预热。外层重复调用时读取窗口从同一起点开始，不能替代多轮任务。无效的 `test_type` 会被拒绝。

既有脚本也可以继续调用 `com.bitlockerdroid.provider` 的旧方法。两种构建对旧方法使用相同的设备范围和操作授权，保留原来的 Bundle 结果格式。选择设备后，可查询卷、扫描和只读测速。直接使用调用方提供的凭据解锁、关闭卷、写入测速、修改文件和修改应用配置分别需要勾选相应操作。

---

## 目录
- [一、基础命令语法](#一基础命令语法)
- [二、硬件加速与基准测试（统一接口）](#二硬件加速与基准测试统一接口)
- [三、卷管理与无头解锁](#三卷管理与无头解锁)
- [四、SAF 文件系统操作 (VFS)](#四saf-文件系统操作-vfs)
- [五、系统模式与高级配置](#五系统模式与高级配置)
- [六、日志与诊断定位](#六日志与诊断定位)
- [七、自动化测试脚本示例](#七自动化测试脚本示例)

---

## 一、基础命令语法

旧的自定义方法继续通过 Android `DocumentsProvider` 调用。标准 SAF 查询和文件流操作沿用 Android 对文档 URI 的访问检查。

### 1.1 常用子命令格式
- **控制调用 (`call`)**:
  ```bash
  adb shell content call --uri content://com.bitlockerdroid.provider --method <方法名> [--arg "<字符串参数>"] [--extra <键>:<类型前缀>:<值>] ...
  ```
- **数据查询 (`query`)**:
  ```bash
  adb shell content query --uri content://com.bitlockerdroid.provider/<路径>
  ```
- **流式读取 (`read`)**:
  ```bash
  adb shell content read --uri content://com.bitlockerdroid.provider/document/<DOC_ID> > <本地输出路径>
  ```
- **流式写入 (`write`)**:
  ```bash
  adb shell content write --uri content://com.bitlockerdroid.provider/document/<DOC_ID> < <本地输入文件>
  ```

### 1.2 Extra 参数类型前缀速查
| 前缀 | Kotlin/Java 类型 | 示例 |
| :---: | :--- | :--- |
| `s` | `String` | `--extra password:s:"MySecretPass"` |
| `b` | `Boolean` | `--extra enabled:b:true` 或 `--extra remember:b:true` |
| `i` | `Int` | `--extra rounds:i:1048576` |
| `l` | `Long` | `--extra offset:l:0` |

含冒号的设备路径或文档 ID 可以通过 `--arg` 传入。Android 的 `content` 命令按冒号拆分 `--extra` 参数。

---

## 二、硬件加速与基准测试（统一接口）

BitLockerDroid 已将 ARMv8 Cryptography Extensions（AES-XTS/CBC 数据加密 + SHA-256 密钥拉伸）纳入同一硬件加速管理接口，支持免重启热切换。

### 2.1 查询硬件加速状态 (`get_hardware_accel`)
查询当前 CPU 硬件指令集支持情况与运行时开启状态。

```bash
adb shell content call --uri content://com.bitlockerdroid.provider --method get_hardware_accel
```
- **返回 Bundle 字段**:
  - `supported` (bool): CPU 是否支持 ARMv8 CE 并通过回环自检（AES 与 SHA256 均支持）
  - `enabled` (bool): 当前底层 C 驱动硬件加速是否生效
  - `pref` (bool): 兼容字段，反映当前进程的生效状态
  - `aes_supported` / `sha2_supported` (bool): 细分算法硬件支持状态

### 2.2 动态热切换硬件加速 (`set_hardware_accel`)
勾选「修改应用设置或切换访问模式」后，可以在运行时切换硬件加速和软件实现。设置会影响后续扇区读写与密钥推导。AES 和 SHA-256 也可分别用 `get_hardware_aes`、`set_hardware_aes`、`get_hardware_sha2`、`set_hardware_sha2` 查询或设置。

```bash
# 启用 ARMv8 硬件加速
adb shell content call --uri content://com.bitlockerdroid.provider --method set_hardware_accel --arg true

# 降级至纯软件算法 (AES 查表 + 软件 SHA-256)
adb shell content call --uri content://com.bitlockerdroid.provider --method set_hardware_accel --arg false
```

### 2.3 密钥拉伸微基准测试 (`benchmark_key_stretching`)
测试 BitLocker 核心密钥拉伸（`stretch_key`，0x100000 轮连续 88 字节哈希迭代，共 2,097,152 次 SHA-256 块运算）的底层耗时。

```bash
adb shell content call --uri content://com.bitlockerdroid.provider --method benchmark_key_stretching --arg 1048576
```
- **返回 Bundle 字段**:
  - `ms`: 耗时毫秒（开启 ARMv8 CE 通常约 100ms；纯软件模式通常约 400~500ms）
  - `hw_enabled`: 当前是否运行于硬件加速模式 (`true` / `false`)

### 2.4 存储性能基准测速 (`run_benchmark`)
对授权设备上已解锁的卷执行连续读写、4 KiB 随机延迟和 IOPS 测速，同时返回 USB 协商速率。默认执行只读测试。写入测速需勾选「运行写入基准测试」。

```bash
# 全量测试 (连续读写 + 4K 随机读写 + 延时 + USB 协商速度)
adb shell content call --uri content://com.bitlockerdroid.provider --method run_benchmark --arg "<设备路径>" --extra test_type:s:all

# 仅测试连续读取
adb shell content call --uri content://com.bitlockerdroid.provider --method run_benchmark --arg "<设备路径>" --extra test_type:s:seq_read

# 仅测试只读维度 (连续读 + 4K 读)
adb shell content call --uri content://com.bitlockerdroid.provider --method run_benchmark --arg "<设备路径>" --extra test_type:s:read_only
```
- **返回 Bundle 关键指标**:
  - `seq_read_mbps` / `seq_write_mbps`: 连续平均吞吐量 (MiB/s)
  - `peak_read_mbps` / `peak_write_mbps`: 连续瞬时峰值吞吐量 (MiB/s)
  - `random_4k_read_ms` / `random_4k_read_iops`: 4K 读延迟 (ms) 与 IOPS
  - `random_4k_write_ms` / `random_4k_write_iops`: 4K 写延迟 (ms) 与 IOPS
  - `usb_speed_mbps` / `usb_speed_desc`: USB 物理协商速度（如 `5000` / `USB 3.0 (5 Gbps SuperSpeed)`）

---

## 三、卷管理与无头解锁

### 3.1 查询卷状态 (`get_volumes_info`)
列出授权设备上的待解锁卷和已解锁卷。

```bash
adb shell content call --uri content://com.bitlockerdroid.provider --method get_volumes_info
```
- **返回 Bundle 字段**:
  - `detected_count` (int): 待解锁卷数量
  - `detected_paths` (ArrayList<String>): 待解锁卷的物理设备路径（如 `/dev/block/vold/public:8,102` 或 `usb://2002/p1`）
  - `unlocked_count` (int): 已解锁卷数量
  - `unlocked_paths` / `unlocked_labels` / `unlocked_guids`: 已解锁卷的路径、卷标与 GUID

### 3.2 命令行无头解锁 (`unlock_volume`)
勾选「使用传入的凭据直接解锁」后，可以传入密码或 48 位恢复密钥，直接解锁授权设备上的卷。交互操作可以使用前面的 `volume unlock`，由设备上的应用确认。命令参数会携带明文凭据，示例中的占位符仅供替换。ADB 调用使用扫描结果给出的分区路径，`offset` 为零。

```bash
# 方式 A：使用用户密码解锁
adb shell content call --uri content://com.bitlockerdroid.provider \
  --method unlock_volume \
  --arg "<设备路径>" \
  --extra password:s:"<密码明文>" \
  [--extra remember:b:true] \
  [--extra offset:l:0]

# 方式 B：使用 48 位数字恢复密钥解锁
adb shell content call --uri content://com.bitlockerdroid.provider \
  --method unlock_volume \
  --arg "<设备路径>" \
  --extra recovery_key:s:"<48 位恢复密钥>"
```
- **返回 Bundle**:
  - 成功：`{success=true, guid=<GUID>}`
  - 失败：`{success=false, error=<错误详情>}`

- **凭据保存**：不传 `remember` 时保持该卷已有凭据和设置；显式传 `true` 才保存，显式传 `false` 则在解锁成功后忘记该卷凭据。失败的解锁不会修改保存项。

### 3.3 锁定与卸载卷 (`lock_volume`)
勾选「关闭卷」后，可同步写入并关闭指定卷。物理设备保持在线。

```bash
adb shell content call --uri content://com.bitlockerdroid.provider --method lock_volume --arg "<设备路径>"
```

### 3.4 重新扫描硬件总线 (`refresh_scan`)
重新探测存储设备。扫描保持现有卷的解锁状态。

```bash
adb shell content call --uri content://com.bitlockerdroid.provider --method refresh_scan
```

---

## 四、SAF 文件系统操作 (VFS)

已解锁的 BitLocker 卷作为根目录供 Android SAF 访问。以下自定义创建、删除、重命名、复制和移动方法需要勾选「修改文件」。每个源和目标文档都必须位于选定设备上。

| 操作 | 对应命令 | 说明 |
| :--- | :--- | :--- |
| **查询所有挂载根** | `adb shell content query --uri content://com.bitlockerdroid.provider/root` | 获取卷名、容量与根 `document_id` |
| **遍历目录内容** | `adb shell content query --uri content://com.bitlockerdroid.provider/document/<PARENT_ID>/children` | 获取目录下的文件与子目录列表 |
| **读取文件内容** | `adb shell content read --uri content://com.bitlockerdroid.provider/document/<DOC_ID> > <本地路径>` | 流式读取文件数据（解密通道） |
| **写入文件内容** | `adb shell content write --uri content://com.bitlockerdroid.provider/document/<DOC_ID> < <本地路径>` | 流式写入数据（流水线加密通道） |
| **创建新文件** | `adb shell content call --uri content://com.bitlockerdroid.provider --method create_document --arg "<PARENT_ID>" --extra display_name:s:"test.bin" --extra mime_type:s:"application/octet-stream"` | 返回新文件的 `document_id` |
| **删除文件** | `adb shell content call --uri content://com.bitlockerdroid.provider --method delete_document --arg "<DOC_ID>"` | 返回 `{success=true}` |
| **重命名文件** | `adb shell content call --uri content://com.bitlockerdroid.provider --method rename_document --arg "<DOC_ID>" --extra display_name:s:"new_name.bin"` | 返回新 `document_id` |
| **复制文件** | `adb shell 'content call --uri content://com.bitlockerdroid.provider --method copy_document --arg "<SRC_ID>\|<TARGET_PARENT_ID>"'` | 返回新 `document_id` |
| **移动文件** | `adb shell 'content call --uri content://com.bitlockerdroid.provider --method move_document --arg "<SRC_ID>\|<SRC_P_ID>\|<TGT_P_ID>"'` | 返回新 `document_id` |
| **搜索文件** | `adb shell content call --uri content://com.bitlockerdroid.provider --method search_documents --arg "<关键字>"` | 在授权设备上已解锁的卷中选取第一个作为搜索根。客户端直接调用 Provider 时可用 `root_id` 指定根。 |

---

## 五、系统模式与高级配置

### 5.1 设置只读挂载模式 (`set_mount_read_only`)

需要勾选「修改应用设置或切换访问模式」。卷级设置适用于授权设备上的卷。全局默认设置适用于整个应用。

```bash
# 对指定卷设置为只读保护
adb shell content call --uri content://com.bitlockerdroid.provider --method set_mount_read_only --arg "<设备路径>" --extra read_only:b:true

# 全局默认只读挂载
adb shell content call --uri content://com.bitlockerdroid.provider --method set_mount_read_only --extra read_only:b:true
```

### 5.2 切换 Root / 非 Root 模式并热重启 (`switch_mode_and_restart`)

需要勾选「修改应用设置或切换访问模式」。即使目标模式与当前相同，此接口也会关闭所有卷、撤销授权并重启应用。重启后硬件加速恢复默认设置，需要重新选择设备并授权。如需在模式相同时保留会话，请使用 `config set mode`。

```bash
# 切换至纯非 Root 模式 (USB Host 模式) 并重启应用
adb shell content call --uri content://com.bitlockerdroid.provider --method switch_mode_and_restart --extra target_root:b:false

# 切换至 Root 模式并重启应用
adb shell content call --uri content://com.bitlockerdroid.provider --method switch_mode_and_restart --extra target_root:b:true
```

### 5.3 Activity 快捷调起
```bash
# 打开主界面 (tab: 0=卷列表, 1=设置)
adb shell am start -n com.bitlockerdroid/.ui.BitLockerSettingsActivity --ei tab 1

# 调起特定卷的解锁弹窗
adb shell am start -n com.bitlockerdroid/.ui.UnlockDialogActivity --es device_path "<设备路径>"
```

---

## 六、日志与诊断定位

### 6.1 Logcat 实时过滤跟踪
```bash
adb logcat -v time -s BitLockerNative BitLockerLog BitLockerDroid UnlockManager BitLockerProvider UsbStorageManager PipelinedUsb
```

### 6.2 连接诊断与设备详情

未授权时可运行 `status` 查看模式、构建信息和授权状态。授权后，以下命令读取所选设备的现有状态，不触发重新扫描、授权弹窗或自动解锁。未知字段返回 `null`。

| 命令 | 返回内容 |
|---|---|
| `auth status` | ADB 操作权限、Root 模式最近一次 su 检查结果 `su_cached` 或免 Root 模式实时 USB 权限 `usb_host` |
| `doctor` | 授权、已知卷与活动会话数量、诊断项 `diagnosis`。自动化脚本可检查其中的 `code`，例如 `USB_PERMISSION_MISSING` |
| `device info '<DEVICE_ID>'` | 型号、传输方式、USB 连接速率、设备能力及关联卷 ID |
| `volume info '<VOLUME_ID>'` | 分区位置、文件系统、加密算法、容量、只读设置和虚拟挂载路径。容量和偏移以字节为单位 |

`device info` 和测速结果 `summary` 的 `usb_link_speed_mbps` 为连接速率，`usb_speed_estimated` 标注估算值，`usb_max_speed_mbps` 为可确认的设备能力。仅当 `usb_speed_limited` 为 true 时提示降速，无法确认时为 null。协议字段分别为 `transport` 和 `usb_transport`。设备查询只读缓存，不触发额外探测。

`diagnosis` 为空表示当前快照未发现已知异常。实际读写能力需通过读写测试验证。Root 权限发生变化时，可在主页「连接与授权」刷新后复查。

### 6.3 导出诊断日志

在授权面板单独勾选「导出整个应用的诊断和崩溃日志」，然后运行

```bash
python tools/bld_cli.py log export --output diagnostic.txt
```

导出范围包括整个应用的滚动日志和最近崩溃记录，可能涉及其他设备。报告沿用应用内的脱敏规则，分享前请检查自由文本。命令按同一快照分段传输，全部成功后才替换目标文件。每次新导出会替换上一次尚未传完的快照。

---

## 七、自动化测试脚本示例

### 脚本 1：全自动加解密回环与 MD5 一致性验证
```bash
#!/bin/bash
set -e
URI="content://com.bitlockerdroid.provider"

# 1. 传入已授权测试卷的根 document_id
ROOT_DOC=${1:?请传入已授权测试卷的根 document_id}
FILE_NAME="autotest-$(date +%s)-$$.bin"

# 2. 创建 10MB 测试文件节点
DOC_RES=$(adb shell content call --uri $URI --method create_document --arg "$ROOT_DOC" --extra display_name:s:"$FILE_NAME" --extra mime_type:s:application/octet-stream)
TARGET_DOC=$(echo "$DOC_RES" | sed -n 's/.*document_id=\([^, }]*\).*/\1/p')

# 3. 本地生成随机数据并写入卷
adb shell "dd if=/dev/urandom of=/data/local/tmp/src.bin bs=1M count=10 2>/dev/null"
SRC_MD5=$(adb shell md5sum /data/local/tmp/src.bin | awk '{print $1}')
adb shell "content write --uri $URI/document/$TARGET_DOC < /data/local/tmp/src.bin"

# 4. 从卷内回读并校验 MD5
adb shell "content read --uri $URI/document/$TARGET_DOC > /data/local/tmp/dst.bin"
DST_MD5=$(adb shell md5sum /data/local/tmp/dst.bin | awk '{print $1}')

if [ "$SRC_MD5" == "$DST_MD5" ]; then
    echo "✅ [通过] 数据 100% 逐字节一致，加解密回环正常！"
else
    echo "❌ [失败] MD5 不一致！SRC=$SRC_MD5 DST=$DST_MD5"
fi

# 5. 清理测试文件
adb shell content call --uri $URI --method delete_document --arg "$TARGET_DOC" > /dev/null
adb shell "rm -f /data/local/tmp/src.bin /data/local/tmp/dst.bin"
```

### 脚本 2：硬件加速 vs 软件模式性能对照测试

勾选「修改应用设置或切换访问模式」后运行下列命令。脚本会在测试结束后恢复原来的加速设置。

```bash
python tools/bld_bench.py run --crypto-only
```
