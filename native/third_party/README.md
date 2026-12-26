# 原生第三方库维护

依赖版本和许可见 [第三方声明](../../THIRD_PARTY_NOTICES.md)。构建使用仓库内的源码，不联网下载。以下归档校验覆盖 FatFs 和 libntfs-3g，不覆盖 Mbed TLS。

## 校验文件系统库

从上游下载以下四个文件到仓库外的同一目录，保留文件名和原始字节。

- FatFs [ff16.zip](https://elm-chan.org/fsw/ff/arc/ff16.zip)，依次应用 [ff16p1.diff](https://elm-chan.org/fsw/ff/patch/ff16p1.diff) 和 [ff16p2.diff](https://elm-chan.org/fsw/ff/patch/ff16p2.diff)。参见[官方补丁说明](https://elm-chan.org/fsw/ff/patches.html)。
- NTFS-3G [ntfs-3g_ntfsprogs-2026.12.17.tgz](https://tuxera.com/opensource/ntfs-3g_ntfsprogs-2026.12.17.tgz)。参见[发布记录](https://github.com/tuxera/ntfs-3g/releases/tag/2026.12.17)。

在仓库根目录用 Linux 或 WSL 运行，需要 Python 3 和 GNU patch。

```sh
python3 -B native/third_party/verify_filesystems.py /path/to/archives
```

脚本先检查四个文件的 SHA-256，再在临时目录应用补丁，禁止模糊匹配。校验只统一源码换行符，不改工作区。新增、缺失或内容不同的 C 源文件和头文件都会报错。

- FatFs 从归档的 `source/` 取五个文件。对 `ff.c` 先应用官方补丁，再按编号应用[本地写入修复](patches/fatfs/README.md)。`ffconf.h` 保留脚本中列出的 Android 配置，并去掉行尾空格。
- libntfs-3g 将 `libntfs-3g/*.c` 映射到 `src/`，保留 `include/ntfs-3g/*.h`。项目维护 `include/config.h`，脚本只检查其中的版本号。构建实际选用的文件见 [CMakeLists.txt](CMakeLists.txt)。

## 升级流程

1. 先对旧版运行回归测试并保存结果。核对上游发布说明、许可、归档摘要及新增或删除的文件，尤其注意配置选项和已有补丁是否被上游吸收。
2. 每个库单独提交。同步源码、构建清单、项目配置、校验脚本的摘要和选项、本文链接及第三方声明。影响用户的改动写入更新日志。
3. 优先在适配层维护项目逻辑。必须修改上游源码时，单独提交最小补丁和回归测试，在 `patches/<库名>/` 记录补丁、原因和移除条件，并让校验脚本在官方补丁之后按编号重放。
4. 重新校验源码，运行下列测试并对比升级前后的结果。Android Release 需覆盖项目配置的全部 ABI。

```sh
bash native/tests/run_host_tests.sh
# 需要 dosfstools 和 exfatprogs。仅使用临时镜像和模拟的 NTFS 调用。
bash native/tests/run_write_faults.sh
BLD_STRICT_WRITE_FAULTS=1 bash native/tests/run_write_faults.sh
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

默认故障测试将已登记的错误表现标为 `XFAIL`，其他异常仍会失败。严格模式遇到任何 `XFAIL` 都返回非零。修复对应问题时同步撤销该项豁免，避免同一问题重新出现时被放过。
