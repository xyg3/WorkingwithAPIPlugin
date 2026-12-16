---
trigger: always_on
description: 后台已落盘文件的删除默认移入回收站
---

# 后台已落盘文件删除规范

当后端代码（Python / Java）需要删除已经落盘保存的本地文件或目录（如会话记录、导出文件、本地配置或用户生成数据）时：

1. **默认移入系统回收站**，而不是直接调用 `unlink()` / `Files.delete()` / `File.delete()` 彻底删除。
2. **Python（Windows）**：复用 `cameo_mcp.web_backend.move_to_recycle_bin(path)`（基于 `shell32.SHFileOperationW` + `FOF_ALLOWUNDO`），零额外第三方依赖。
3. **Java（Windows）**：优先使用 `java.awt.Desktop.getDesktop().moveToTrash(file)`（JDK 9+ 原生支持，跨平台且无需额外依赖）。
4. 仅在明确属于临时锁文件/原子写入中间文件（如 `.tmp`）或用户明确要求“彻底删除”时，才允许直接永久删除。
