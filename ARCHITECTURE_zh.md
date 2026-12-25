# BitLockerDroid 架构与性能概览文档

<p align="center">
  <a href="ARCHITECTURE.md">English</a> | <b>简体中文</b>
</p>

本文档阐述 **BitLockerDroid (BitUnlocker)** 的内部系统架构、I/O 传输链路、密码学加速实现、混合文件系统设计、安全防护边界以及完整的实测基准数据集。

---

## 目录

- [1. 整体分层架构](#1-整体分层架构)
- [2. 双模式底层 I/O 传输链路](#2-双模式底层-io-传输链路)
  - [2.1 Root 模式：三级块设备访问架构](#21-root-模式三级块设备访问架构)
  - [2.2 免 Root 模式：用户态 USB BOT 状态机与 SAF 双缓冲队列](#22-免-root-模式用户态-usb-bot-状态机与-saf-双缓冲队列)
  - [2.3 内核驱动与用户态 USB 交接策略](#23-内核驱动与用户态-usb-交接策略)
- [3. 密码学引擎与 ARMv8 硬件加速](#3-密码学引擎与-armv8-硬件加速)
  - [3.1 密钥派生链路 (SHA-256 / VMK / FVEK)](#31-密钥派生链路-sha-256--vmk--fvek)
  - [3.2 ARMv8-CE 4 路超标量交织流水线](#32-armv8-ce-4-路超标量交织流水线)
  - [3.3 运行时硬件探测与自检回退机制](#33-运行时硬件探测与自检回退机制)
- [4. 混合文件系统引擎与全局挂载](#4-混合文件系统引擎与全局挂载)
  - [4.1 读写分离架构与 64KB LRU 块缓存](#41-读写分离架构与-64kb-lru-块缓存)
  - [4.2 引导扇区虚拟重定向 (Boot Sector Redirection)](#42-引导扇区虚拟重定向-boot-sector-redirection)
  - [4.3 全局 FUSE 守护进程与跨进程缓存一致性](#43-全局-fuse-守护进程与跨进程缓存一致性)
- [5. 内存安全、写屏障与二进制加固](#5-内存安全写屏障与二进制加固)
  - [5.1 扇区级元数据写屏障 (Write Barrier)](#51-扇区级元数据写屏障-write-barrier)
  - [5.2 JNI 会话槽位注册表 (防 Use-After-Free)](#52-jni-会话槽位注册表-防-use-after-free)
  - [5.3 编译期安全加固与 16 KB 页面对齐](#53-编译期安全加固与-16-kb-页面对齐)
- [6. 实测性能基准数据集](#6-实测性能基准数据集)
  - [6.1 P202 存储基线](#61-p202-存储基线)
  - [6.2 历史密钥拉伸测试](#62-历史密钥拉伸测试)
  - [6.3 历史 Lexar 闪存盘测试](#63-历史-lexar-闪存盘测试)
  - [6.4 历史闪存盘双模式对比](#64-历史闪存盘双模式对比)

---

## 1. 整体分层架构

```
                       外接 USB OTG 加密存储设备
                                   │
         ┌─────────────────────────┴─────────────────────────┐
         ▼                                                   ▼
【免 Root 运行模式】                                 【Root 运行模式】
Android USB Host API (android.hardware.usb)        Linux 内核块设备节点 (/dev/block/vold/*)
         │                                                   │
         ▼                                                   ▼
PipelinedUsbCommunication + UsbBotTransport        三级块 I/O (Direct pread / bitlocker_io 守护进程)
(16KB USBDEVFS_BULK 同步分片 + 严格 BOT 状态机)      (4MB 扩容匿名管道 + writev + 块队列 sysfs 调优)
         │                                                   │
         └─────────────────────────┬─────────────────────────┘
                                   │
                                   ▼
                   [BitLocker 探测器 (BitLockerDetector)]
                   扫描 -FVE-FS- 签名、MBR/GPT 分区拓扑与子分区偏移
                                   │
                                   ▼
                   [DislockerCore 本地核心引擎 (JNI / C)]
                   mbedtls + ARMv8-CE (SHA-256 stretch, AES-CCM, VMK -> FVEK)
                   JNI 16 槽位会话注册表 + 扇区级元数据写屏障拦截
                                   │
         ┌─────────────────────────┴─────────────────────────┐
         ▼                                                   ▼
【只读解析与目录枚举通道 (Kotlin)】                  【写入修改与 FUSE 挂载通道 (Native C)】
CachedBlockSource (64KB 扇区对齐块 / 4MB LRU)       延迟初始化写入器 (Lazy Writer Initialization)
 ├── NtfsReader  (MFT 记录与 Runlist 解析)           ├── libntfs-3g (ntfs3g_device.c: NTFS 写入/脏位修复)
 ├── ExFatReader (簇链、位图与目录项解析)            └── FatFs      (fatfs_device.c: FAT32 & exFAT 写入)
 └── Fat32Reader (FAT 表与长文件名解析)
         │                                                   │
         └─────────────────────────┬─────────────────────────┘
                                   │
         ┌─────────────────────────┼─────────────────────────┐
         ▼                         ▼                         ▼
【SAF 存储访问框架】         【局域网无线共享】        【全局 POSIX 虚拟挂载】
BitLockerDocumentsProvider  LanWebServer / WebDAV    bitlocker_fuse_daemon (Root)
+ DocumentWritePipeline     (HTTP 范围流 / WebDAV)   挂载至 /storage/XXXX-XXXX
(512KB 双缓冲异步乒乓写队列)                          (SIGUSR1 跨进程缓存失效重挂载)
```

---

## 2. 双模式底层 I/O 传输链路

卷适配层 `io.c` 负责分区偏移、写保护和坏扇区恢复。独立的 `bld_block_device` 模块通过不透明句柄 `dis_device_t` 管理描述符、守护进程和通信锁。`block_device.h` 接口使用绝对字节偏移，只有完整传输才算成功。Root 管道和 USB Host 套接字共用分帧协议，协议失步后停用通道，不补零、不重放写入。调用方必须在关闭前显式同步，旧版 `dd` 回退路径无法确认同步成功。

### 2.1 Root 模式：三级块设备访问架构

在 `native/dislocker/src/block_device.c` 与 `native/daemon/io_daemon.c` 中，Root 模式采用三级渐进式块设备访问机制：

1. **Tier 1 — 直接文件描述符访问 (`pread` / `pwrite`)**：若当前进程上下文受 SELinux 策略允许直接打开块设备，则直接通过系统调用读写。
2. **Tier 2 — 常驻特权 I/O 守护进程 (`bitlocker_io`)**：针对 Android 应用沙箱无法直接打开 `/dev/block/*` 的常规情况，通过 `su` 启动单一常驻守护进程 `libbitlocker_io.so`。
   - **消除进程派生开销**：块设备仅在会话建立时打开一次，后续扇区读写通过二进制协议（魔数 `0x4249544C`）在标准输入/输出匿名管道上传输，避免 `su -c dd` 每次请求产生约 30~50 ms 的 `fork`/`exec` 开销。
   - **管道扩容与向量化写入**：初始化时通过 `fcntl(fd, F_SETPIPE_SZ, ...)` 将内核管道缓冲区阶梯式扩容至最高 **4 MB**，并使用 `writev` 合并响应头与数据载荷，减少系统调用次数。
   - **内核块队列参数调优**：守护进程打开块设备后，自动向 `/sys/dev/block/<maj>:<min>/queue/` 写入调优参数（`read_ahead_kb = 2048`、`max_sectors_kb = 1024`、`nr_requests = 256`），提升顺序预读与请求合并效率。
3. **Tier 3 — 单次命令回退 (`su -c dd`)**：仅在找不到可信的守护进程文件时回退。握手期间管道中断，在任何块操作前重试一次。握手未成功则中止打开卷，已建立的会话不会重放写入。

### 2.2 免 Root 模式：用户态 USB BOT 状态机与 SAF 双缓冲队列

免 Root 模式受限于 Android 权限沙箱，通过以下三层机制协同工作：

1. **JNI `USBDEVFS_BULK` 同步传输 (`native/libaums_compat/usb.c`)**：
   - 受 Linux 内核 `MAX_USBFS_BUFFER_SIZE` 限制，单次 `USBDEVFS_BULK` `ioctl` 最大传输长度为 **16 KB**（16,384 字节）。
   - JNI 封装在同一次系统调用内捕获并返回 `-errno`，避免了通过 Android Java API `UsbDeviceConnection.bulkTransfer()` 丢失底层真实错误码（如 `-ETIMEDOUT` `-110` 或 `-EPIPE` `-32` Endpoint Halt）的问题。
2. **严格串行 BOT 协议状态机 (`UsbBotTransport.kt`)**：
   - 在用户态显式维护 `CBW (31B)` → `DATA_IN / DATA_OUT` → `CSW (13B)` 四阶段状态转换与 Tag 校验。
   - 遵循 USB Mass Storage BOT 6.7 规范：当读取 CSW 遇到 Endpoint Stall (`-EPIPE`) 时，自动在 Bulk-In 端点执行 `USBDEVFS_CLEAR_HALT` 并重读同一 Tag 的 CSW；在未完成完整 BOT Reset 及双端点 Halt 清理前，严禁重放写命令或发送新 CBW，防止写损坏。
3. **SAF 512KB 双缓冲写流水线 (`DocumentWritePipeline.kt`)**：
   - 在 `BitLockerDocumentsProvider` 接收写入流时，采用容量为 2 的 `ArrayBlockingQueue<Slot>`（每槽默认 **512 KB**）构建生产者-消费者模型，使上层 SAF `InputStream` 数据读取与底层加密落盘交叠执行。
   - **严格事务完成语义**：队列仅负责流式缓冲，最终返回前强制执行 `writer.truncate()` 与 `writer.sync()`，只有底层物理刷盘成功才向调用方确认写入完成。

### 2.3 内核驱动与用户态 USB 交接策略

当外接固态硬盘（PSSD）在内核态使用 UAS（USB Attached SCSI）接口配置，随后切换到免 Root 用户态 BOT 模式（或反之）时：
- **接管阶段 (`PipelinedUsbCommunication.init`)**：不仅调用 `claimInterface(usbInterface, true)` 剥离内核驱动，还显式调用 `setInterface(usbInterface)` 强制切换至 BOT Alternate Setting，防止接口停留在内核遗留的 UAS Alternate Setting 导致传输超时。
- **交还阶段 (`resetForKernelHandoff` & `UsbKernelHandoffPolicy.kt`)**：在保持 `usbfs` 接口占有的前提下先执行 `USBDEVFS_RESET`，随后再释放接口并关闭连接，确保 Linux 内核重新枚举并干净绑定 `uas` / `usb-storage` 驱动。

---

## 3. 密码学引擎与 ARMv8 硬件加速

### 3.1 密钥派生链路 (SHA-256 / VMK / FVEK)

1. **元数据解析 (`metadata.c`)**：扫描卷头 `-FVE-FS-` 或 BitLocker To Go 签名，读取三份冗余 FVE 元数据块（`information_off[0..2]`）并校验 CRC32 与数据集结构。
2. **密钥拉伸 (`vmkey.c`)**：针对用户密码或 48 位恢复密钥，执行 BitLocker 标准的 **1,048,576 轮（`0x100000`）SHA-256 迭代拉伸**（每轮对 88 字节结构体进行两次 SHA-256 压缩块计算，合计 2,097,152 次 SHA-256 块运算）。
3. **VMK 与 FVEK 解密**：使用拉伸后的密钥通过 **AES-CCM** 解密卷主密钥（VMK），再由 VMK 解密全卷加密密钥（FVEK，支持 AES-XTS 128/256 与无扩散器 AES-CBC 128/256）。对于 Vista 时代遗留的 `AES-CBC + Elephant Diffuser` 卷，引擎在初始化阶段显式拒绝挂载以防止静默数据损坏。

### 3.2 ARMv8-CE 4 路超标量交织流水线

在 `arm64-v8a` 架构下，`aes_xts_armv8ce.c` 与 `sha256_armv8ce.c` 使用 ARMv8-A Cryptography Extensions 内联指令（`vaeseq_u8`、`vaesdq_u8`、`vaesmcq_u8`、`vaesimcq_u8`、`vsha256hq_u32` 等）：

- **4 路指令级并行交织（4-Way Interleaving）**：在扇区加解密循环中，单次迭代同时计算 4 个连续 16 字节 AES 块的 GF($2^{128}$) 调整值（Tweak `t0..t3`），并将 4 个数据块的 `AESE`/`AESMC`（或 `AESD`/`AESIMC`）指令交错排布。这种设计充分利用了现代 Cortex-A / Kryo 核心的超标量乱序执行管道，消除了单块前序轮次间的寄存器数据依赖停顿（Pipeline Stall）。
- **无分支 GF($2^{128}$) 乘法**：XTS 模式的 $\alpha$ 乘运算通过纯寄存器位操作与掩码 `0x87ULL & (-(int64_t)carry)` 实现，避免了软件查表带来的缓存访问延迟与侧信道特征。

### 3.3 运行时硬件探测与自检回退机制

- 引擎在首次调用时通过 `getauxval(AT_HWCAP)` 检查 `HWCAP_AES` 与 `HWCAP_SHA2` 标志位。
- **强制回环自检 (`armv8ce_self_test`)**：即使 CPU 报告支持硬件指令，引擎仍会使用内置标准测试向量执行一次完整的 AES-XTS / AES-CBC 加密-解密回环对比与 NIST SHA-256 摘要校验。仅当自检 100% 匹配时才启用硬件路径，否则自动降级至 `mbedtls` / 纯 C 实现。
- 两种构建均可在应用设置或通过授权后的 ADB 热切换硬件加速与软件实现，便于进行单变量 A/B 性能对照。

---

## 4. 混合文件系统引擎与全局挂载

### 4.1 读写分离架构与 64KB LRU 块缓存

为了兼顾解锁后的快速目录浏览与完整的文件写入能力，`DislockerCore` 采用了**读写通道分离、写入器按需延迟挂载（Lazy Writer Initialization）**的设计：

1. **只读解析通道（Kotlin 层）**：
   - 解锁后默认仅初始化只读 `VolumeReader`（`NtfsReader`、`ExFatReader`、`Fat32Reader`），不触发任何底层写入器挂载。
   - 所有读取请求经由 `CachedBlockSource` 代理：将上层任意字节偏移与长度的请求（如读取 4 字节 FAT 表项或 1KB MFT 记录）自动对齐并聚合为 **64 KB** 的整块扇区解密操作，并在内存中维护最多 64 个块（**4 MB**）的 LRU 缓存。
   - **安全擦除**：当缓存块被淘汰（`removeEldestEntry`）或卷关闭（`clear`）时，显式使用 `Arrays.fill(block, 0)` 将明文缓存清零。
2. **写入修改通道（Native C 层）**：
   - 当发生文件新建、写入、重命名、删除或截断时，`DislockerCore` 才按需挂载底层 C 驱动：
     - **NTFS**：调用裁剪版 **`libntfs-3g`**（`ntfs3g_device.c`）。
     - **FAT32 与 exFAT**：统一调用开启了 `FF_FS_EXFAT = 1`、`FF_USE_LFN = 3`（UTF-8 动态堆缓冲）与 `FF_LBA64 = 1` 的 **ChaN `FatFs`** 引擎（`fatfs_device.c`）。

### 4.2 引导扇区虚拟重定向 (Boot Sector Redirection)

BitLocker 在加密 FAT32 / exFAT 分区时，会将原始文件系统的引导扇区（Sector `0..nb_backup_sectors`）备份至加密卷内部的 `boot_sectors_backup` 偏移处，而将物理起始扇区替换为包含 `-FVE-FS-` 签名的 BitLocker 卷头。

在 `fatfs_device.c` 与 `ntfs3g_device.c` 的底层 `disk_read_internal` / `disk_write_internal` 中，驱动实现了透明偏移重定向：当文件系统请求访问逻辑偏移 `[0, backup_bytes)` 时，自动重定向至物理偏移 `[boot_sectors_backup, boot_sectors_backup + backup_bytes)` 进行加解密读写，从而让标准 `FatFs` 与 `libntfs-3g` 能够直接识别并操作加密卷。

### 4.3 全局 FUSE 守护进程与跨进程缓存一致性

在 Root 模式下，`bitlocker_fuse_daemon`（编译为 `libbitlocker_fuse.so`）通过 `su -mm` 进入 PID 1 全局挂载命名空间，打开 `/dev/fuse` 并将解密卷挂载至 `/storage/XXXX-XXXX`：

- **跨进程缓存同步 (`SIGUSR1`)**：由于应用进程的 SAF `DocumentsProvider` 与独立的 `bitlocker_fuse_daemon` 进程各自持有文件系统上下文，当应用通过 SAF 完成写入、创建或删除操作后，会向 FUSE 守护进程发送 `SIGUSR1` 信号。FUSE 守护进程在主事件循环顶部检测到 `g_cache_dirty` 标志后，安全卸载并重新挂载内部 `ntfs-3g` / `FatFs` 实例，防止出现跨进程元数据脏读。

---

## 5. 内存安全、写屏障与二进制加固

### 5.1 扇区级元数据写屏障 (Write Barrier)

为防止上层文件系统驱动 Bug 或异常偏移计算覆写 BitLocker 关键元数据导致全盘密钥永久丢失，`dislocker.c`（`dis_write_encrypted` / `dis_encrypt_region`）与 `access.c`（`dis_encrypt_sector`）在最底层强制执行写屏障检查：
- 拒绝任何目标偏移位于卷头保护区（`offset < nb_backup_sectors * sector_size`，默认前 8,192 字节）的写请求；
- 拒绝任何目标偏移落入三处 64 KB FVE 元数据块区间（`[information_off[i], information_off[i] + 0x10000)`，$i \in \{0,1,2\}$）的写请求；
- 一旦触发写屏障，立即返回 `-EPERM` 并中止 I/O。

### 5.2 JNI 会话槽位注册表 (防 Use-After-Free)

`dislocker_jni.c` 不直接信任 Java 层传入的 `jlong` 指针，而是维护了容量为 16 的全局静态槽位表 `g_sessions`：
- 每次 JNI I/O 调用通过 `slot_acquire(handle)` 校验句柄有效性并获取该槽位的独立 `pthread_mutex_t`；
- 关闭会话时，`slot_take(handle)` 在全局锁下将该槽位标记为 `closing = 1`，使后续并发到达的 `slot_acquire` 立即返回 `NULL`（抛出干净的 `IllegalStateException`），随后释放全局锁并等待槽位锁排空在途 I/O，最后执行 `dis_secure_zero` 清零 FVEK 密钥并释放内存。

### 5.3 编译期安全加固与 16 KB 页面对齐

`native/CMakeLists.txt` 对所有原生目标（`libdislocker.so`、`libbitlocker_io.so`、`libbitlocker_fuse.so`、`libusb-lib.so`、`liberrno-lib.so`）统一启用：
- `_FILE_OFFSET_BITS=64`：确保 32 位 ABI (`armeabi-v7a`) 下 `off_t` 为 64 位，支持大于 2 GiB 的分区偏移；
- `_FORTIFY_SOURCE=2` 与 `-fstack-protector-strong`：开启 libc 边界检查与栈溢出保护；
- `-Wl,-z,relro` 与 `-Wl,-z,now`：启用完整重定位只读（Full RELRO），防止 GOT 表覆写；
- `-Wl,-z,max-page-size=16384`：显式将 ELF 段对齐至 16 KB 边界，满足 Android 15+ 16 KB 页面大小设备要求。

---

## 6. 实测性能基准数据集

### 6.1 P202 存储基线

2026-12-25 (UTC) 使用 [v1.5.0 正式版](https://github.com/Linoleic/BitLockerDroid/releases/tag/v1.5.0)（190）在小米平板 6S Pro 上测试。系统为 Android 16、Linux 5.15，骁龙 8 Gen 2 的 AES 与 SHA-2 硬件加速均开启。HIKSEMI P202 1 TB 支持 10 Gbps，本次实际连接为 5 Gbps。Root 使用内核 UAS 驱动，免 Root 通过 Android USB Host 使用 BOT。

[Standard 复测方法](perf_eval.md)保留系统页缓存并轮换读取区域。每卷每种模式测三批，每批预热 3 轮，正式采样 10 轮。下表先用每批正式轮的总工作量除以总计时，再取三批中位数。顺序读写单位为 **MiB/s**，4 KiB 随机读写单位为 **IOPS**。算法名称沿用应用导出值。

| 模式 | 卷 | 文件系统 | 加密算法 | 顺序读 | 顺序写 | 随机读 | 随机写 |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: |
| Root | NC | NTFS | AES-128 | 369.2 | 175.4 | 4833.3 | 257.3 |
| Root | NX | NTFS | AES-XTS-128 | 361.7 | 184.7 | 4482.9 | 254.6 |
| Root | EC | exFAT | AES-128 | 363.9 | 183.1 | 4429.2 | 174.2 |
| Root | EX | exFAT | AES-XTS-128 | 370.4 | 194.4 | 4447.7 | 148.7 |
| Root | FC | FAT32 | AES-128 | 363.6 | 169.6 | 4380.3 | 147.0 |
| Root | FX | FAT32 | AES-XTS-128 | 496.1 | 168.7 | 3307.3 | 151.7 |
| 免 Root | NC | NTFS | AES-128 | 73.4 | 38.1 | 2357.9 | 290.8 |
| 免 Root | NX | NTFS | AES-XTS-128 | 71.6 | 39.3 | 2329.8 | 276.4 |
| 免 Root | EC | exFAT | AES-128 | 72.4 | 61.6 | 2220.7 | 319.4 |
| 免 Root | EX | exFAT | AES-XTS-128 | 72.4 | 65.6 | 2327.0 | 111.4 |
| 免 Root | FC | FAT32 | AES-128 | 72.7 | 46.8 | 2334.7 | 108.9 |
| 免 Root | FX | FAT32 | AES-XTS-128 | 72.4 | 47.6 | 2274.7 | 110.3 |

- **测量范围**：读取到解密缓冲区，写入卷内临时文件，顺序写计入末尾同步，随机写计入每次同步。写后回读在计时之外。独立 AES 运算、SAF 和 FUSE 文件复制需要另测。

36 组写后回读均通过，测速任务未报告同步或清理失败。两次从 Root 切换至免 Root 时，内核均记录 `Synchronize Cache(10) failed`（`hostbyte=0x07`），与 v1.4.0 相同。未测试断电持久性。

与下方 v1.4.0 同卷对照，免 Root 六卷顺序读写均提高。Root 下 FX 的 4 KiB 随机读三批均较低，中位数下降 10.6%，本次三批相对极差为 2.0%。这项差异值得配对复测，单次跨日期对照无法确定原因。

#### v1.4.0 历史对照

2026-12-13 使用 [v1.4.0 正式版](https://github.com/Linoleic/BitLockerDroid/releases/tag/v1.4.0)（189）在小米平板 6S Pro 上测试。系统为 Android 16、Linux 5.15，骁龙 8 Gen 2 的 AES 与 SHA-2 硬件加速均开启。HIKSEMI P202 1 TB 支持 10 Gbps，本次实际连接为 5 Gbps。Root 使用内核 UAS 驱动，免 Root 通过 Android USB Host 使用 BOT。

| 模式 | 卷 | 文件系统 | 加密算法 | 顺序读 | 顺序写 | 随机读 | 随机写 |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: |
| Root | NC | NTFS | AES-128 | 353.5 | 170.0 | 4352.5 | 245.1 |
| Root | NX | NTFS | AES-XTS-128 | 342.9 | 179.9 | 4743.9 | 246.1 |
| Root | EC | exFAT | AES-128 | 323.7 | 178.5 | 4111.7 | 168.2 |
| Root | EX | exFAT | AES-XTS-128 | 355.3 | 188.1 | 4392.5 | 135.9 |
| Root | FC | FAT32 | AES-128 | 346.8 | 165.9 | 4477.8 | 138.7 |
| Root | FX | FAT32 | AES-XTS-128 | 442.9 | 177.6 | 3697.9 | 139.8 |
| 免 Root | NC | NTFS | AES-128 | 67.1 | 30.7 | 1956.7 | 244.8 |
| 免 Root | NX | NTFS | AES-XTS-128 | 63.3 | 32.0 | 1756.1 | 230.4 |
| 免 Root | EC | exFAT | AES-128 | 64.1 | 53.9 | 1852.8 | 320.6 |
| 免 Root | EX | exFAT | AES-XTS-128 | 62.6 | 44.9 | 1592.9 | 90.7 |
| 免 Root | FC | FAT32 | AES-128 | 66.3 | 41.7 | 1774.8 | 102.0 |
| 免 Root | FX | FAT32 | AES-XTS-128 | 64.9 | 40.6 | 1898.9 | 104.2 |

- **波动**：免 Root 的 EX 卷随机读写相对极差分别为 45.7% 和 40.7%（最高与最低之差除以中位数）。复测应逐卷、同模式对照，避免用单批成绩判断回退。
- **校验**：36 组写后回读全部通过。两次从 Root 切到免 Root 时，内核均报告 `Synchronize Cache(10) failed`（`hostbyte=0x07`）。原因未明，本次没有测试断电持久性。

**历史对照**：早期 P202 的 Root 测试在读取前清缓存，预热一轮后取五轮算术平均值。NTFS 和 exFAT 的 AES-XTS 卷顺序读为 77.02–78.77 MB/s，写为 50.29–53.17 MB/s。测试方法和单位不同，不能据此计算版本提速比例。

### 6.2 历史密钥拉伸测试

以下密钥拉伸和 Lexar 测试使用骁龙 8 Gen 2、Android 16 和 Linux 5.15，预热一轮后取五轮算术平均值。

BitLocker 密钥拉伸使用 1,048,576 轮 SHA-256。

| 实现方案 | 算术平均耗时 (ms) | 最低耗时 (ms) | 最高耗时 (ms) | 硬件加速比 | 离散度 (RSD) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **ARMv8 CE 硬件加速** | **197.65 ~ 207.51** | 158.97 | 227.50 | **3.86x ~ 4.13x** | ±11.9% |
| **纯 C 软件后备实现** | 801.73 ~ 815.56 | 734.77 | 938.64 | 1.00x (基线) | ±10.3% |

### 6.3 历史 Lexar 闪存盘测试

Lexar JumpDrive 32 GB，USB 3.0 BOT，Root 模式。读取前清缓存，写入计时包含同步。

#### 连续读写吞吐性能 (MB/s)

| 分区与加密配置 | 连续读取均值 (MB/s) | 读瞬时峰值 (Peak) | 读取离散度 (RSD) | 连续写入均值 (MB/s) | 写瞬时峰值 (Peak) | 写入离散度 (RSD) |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **NTFS (AES-XTS)** | **52.16** | 61.32 | ±11.4% | **16.92** | 23.96 | ±30.7% |
| **NTFS (AES-CBC)** | **37.09** | 43.50 | ±12.8% | **12.34** | 20.05 | ±36.2% |
| **exFAT (AES-XTS)** | **66.46** | 79.51 | ±19.3% | **15.96** | 25.33 | ±38.2% |
| **exFAT (AES-CBC)** | **58.36** | 79.32 | ±21.7% | **17.72** | 29.47 | ±47.6% |
| **FAT32 (AES-XTS)** | **57.25** | 79.08 | ±23.8% | **10.43** | 13.33 | ±18.9% |
| **FAT32 (AES-CBC)** | **74.53** | 96.02 | ±20.5% | **9.98** | 12.55 | ±18.1% |

#### 4K 随机访问性能

| 分区与加密配置 | 4K 读取延时 / IOPS | 读延时离散度 (RSD) | 4K 写入延时 / IOPS | 写延时离散度 (RSD) |
| :--- | :--- | :--- | :--- | :--- |
| **NTFS (AES-XTS)** | **1.98 ms** (507.9 IOPS) | ±9.7% | **7.24 ms** (138.5 IOPS) | ±6.5% |
| **NTFS (AES-CBC)** | **2.00 ms** (501.7 IOPS) | ±5.4% | **6.01 ms** (173.3 IOPS) | ±24.4% |
| **exFAT (AES-XTS)** | **2.00 ms** (503.2 IOPS) | ±8.6% | **9.15 ms** (110.9 IOPS) | ±13.4% |
| **exFAT (AES-CBC)** | **2.16 ms** (475.6 IOPS) | ±19.2% | **8.15 ms** (122.9 IOPS) | ±4.0% |
| **FAT32 (AES-XTS)** | **1.97 ms** (508.1 IOPS) | ±4.3% | **8.62 ms** (126.2 IOPS) | ±30.4% |
| **FAT32 (AES-CBC)** | **2.40 ms** (427.6 IOPS) | ±19.6% | **9.65 ms** (106.4 IOPS) | ±17.4% |

### 6.4 历史闪存盘双模式对比

> [!NOTE]
> 早期双模式对照使用 Tier 2 USB 3.0 闪存盘，取 10 轮算术平均值。读取前未逐轮清理页缓存，Root 顺序读取成绩可能受缓存和预读影响。

| 评估维度与指标 | 免 Root 模式 (USB Host + 双缓冲) | Root 模式 (内核块设备直通) | 差异倍数 |
| :--- | :--- | :--- | :--- |
| **全卷连续读取吞吐** | 43.25 MB/s | **107.52 MB/s** | **2.49x** |
| **全卷连续写入吞吐** | 12.97 MB/s | **22.98 MB/s** | **1.77x** |
| **4K 随机读取平均延时** | 1.33 ms (752 IOPS) | **0.97 ms** (1,031 IOPS) | **延时降低 27.1%** |
| **4K 随机写入平均延时** | 9.25 ms (108 IOPS) | **5.20 ms** (192 IOPS) | **延时降低 43.8%** |
| **50MB 大文件端到端写入** | 8.14 MB/s | **34.52 MB/s** | **4.24x** |
| **50MB 大文件端到端读取** | 13.76 MB/s | **21.12 MB/s** | **1.53x** |
