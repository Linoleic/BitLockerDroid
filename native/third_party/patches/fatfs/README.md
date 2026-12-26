# FatFs R0.16 patch 2 本地补丁

按文件名前缀顺序应用。升级时逐项移除已由上游覆盖的补丁，须同时通过源码校验和对应的镜像故障测试。仅对明确可重试的同步步骤保留状态，不能据此假设任意磁盘错误都可恢复。

- 0001 保留失败的目录写入和 CTRL_SYNC 的待同步标记。上游在 FAT 和 exFAT 均只在同步成功后清除标记时可移除。参见 [ESP-IDF #19588](https://github.com/espressif/esp-idf/issues/19588) 和 [PR #19615](https://github.com/espressif/esp-idf/pull/19615)。
