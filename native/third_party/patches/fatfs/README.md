# FatFs R0.16 patch 2 本地补丁

按文件名前缀顺序应用。升级时逐项移除已由上游覆盖的补丁，须同时通过源码校验和对应的镜像故障测试。仅对明确可重试的同步步骤保留状态，不能据此假设任意磁盘错误都可恢复。

- 0001 保留失败的目录写入和 CTRL_SYNC 的待同步标记。上游在 FAT 和 exFAT 均只在同步成功后清除标记时可移除。参见 [ESP-IDF #19588](https://github.com/espressif/esp-idf/issues/19588) 和 [PR #19615](https://github.com/espressif/esp-idf/pull/19615)。
- 0002 备用 FAT 表写入失败时返回错误并保留脏扇区。上游能报告错误并在重试时恢复两份 FAT 表的一致性后可移除。参见 [Mileage Tracker #844](https://github.com/RedEvoRS/esp32-gps-mileage-tracker/issues/844)。
- 0003 在 FAT32 FSInfo 写入或 exFAT 卷引导扇区读写失败时保留更新标记、丢弃无效缓存并返回错误。上游满足上述三项时可移除。参见 [ESP-IDF #19589](https://github.com/espressif/esp-idf/issues/19589) 和 [PR #19616](https://github.com/espressif/esp-idf/pull/19616)，本项目还要求向调用方报告错误。
