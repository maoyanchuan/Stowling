<p align="center">
  <img src="src/main/resources/assets/stowling/icon.png" width="96" alt="Stowling">
</p>

<h1 align="center">Stowling</h1>

<p align="center">
  面向 Minecraft 客户端的自动化仓储与任务助手，内置网页控制台，轻松管理坐标、库存与日常任务。
</p>

<p align="center">
  Minecraft ~26.2 · Fabric Client · Java 25+ · MIT License
</p>

---

## 核心功能

- **自动化任务**：支持掉落物拾取、自动分类、整理分类区、刷新缓存、自动进食、自动合成补货、自动收集材料与移动任务。
- **网页控制台**：提供状态概览、任务管理与运行监控、坐标与区域管理、背包管理、库存管理与账号权限管理，支持浅色主题切换。
- **潜影盒与仓库协同**：支持多箱存取、拆装盒、溢出打包与库存记账，减少重复跑箱。

## 前置依赖

- **Minecraft**：`~26.2`
- **Fabric Loader**：`>=0.19.3`
- **Java**：`>=25`
- **必装模组**：
  - Fabric API
  - Baritone (`>=1.19.0`)
  - Chest Tracker (`>=2.8.4 <2.9`)
  - YetAnotherConfigLib v3 (`>=3.9.0`)
- **可选联动**：Litematica

## 安装与快速开始

1. 下载 Stowling 及上述必装前置模组，一起放入客户端的 `mods` 文件夹。
2. 启动游戏进入存档，打开 Stowling 菜单启用网页控制台并获取本地访问地址。
3. 在网页控制台记录坐标与分类区域，新建并启用需要的任务即可开始运行。

## 注意事项

- 本模组为纯客户端模组，仅在本地客户端运行，无需服务端安装。
- 在多人服务器使用时，请自觉遵守服务器关于自动化模组的规则。
- 遇到问题或有功能建议，欢迎在仓库 Issues 中反馈。

## 从源码构建

在项目根目录执行 `./gradlew build`（Windows 使用 `.\gradlew.bat build`），构建产物位于 `build/libs/`。

## 许可证与致谢

本项目采用 [MIT License](LICENSE) 开源。感谢 Fabric、Baritone、Chest Tracker 与 YetAnotherConfigLib 等开源项目。
