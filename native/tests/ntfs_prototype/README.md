# NTFS 扩展写入实验（仅限主机）

从仓库根目录运行，需要与 [一次性镜像回归](../crash_images.md) 相同的 Linux 环境及 GNU patch。

```sh
LC_ALL=C python3 -B native/tests/run_ntfs_prototype.py growth batches
LC_ALL=C python3 -B native/tests/run_ntfs_prototype.py blocks batch-blocks
```

脚本在私有临时目录复制 libntfs-3g 并应用补丁。两份探针复用同一适配层、编译参数和测试逻辑，不改动仓库内的库或 Android 构建。任一版本存在 ISSUE 时，比较命令仍运行另一版本，最后返回非零。逐块诊断有已知问题，不能作为通过条件。

实验仅覆盖连续扩展普通未压缩、未加密、无属性列表的未命名数据流。将提前写回文件记录替换为标记记录待写，依赖项目适配层在扩展写入成功返回前调用 ntfs_inode_sync。失败回滚时也不提前发布尚未恢复映射的文件记录。涉及常驻属性、稀疏文件、压缩文件、复杂分片及其他调用者的行为不能从本样本外推。

此补丁没有事务日志，不能把卷分配位图、目录索引和文件记录变成原子更新。仅供实验，禁止将其加入正式依赖的补丁重放清单。
