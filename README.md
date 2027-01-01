<div align="center">

<img src="docs/icon.png" width="96" height="96" alt="XHS SaveFix" />

# XHS SaveFix

解除小红书「作者已关闭保存」，支持去水印、原图原画直下、评论区存图与批量保存。

<p>
  <a href="https://github.com/haikow/xhs-savefix/releases/latest"><img src="https://img.shields.io/github/v/release/haikow/xhs-savefix?style=flat-square&color=FF2442&label=Release" alt="Release" /></a>
  <img src="https://img.shields.io/badge/Android-5.1%2B%20%C2%B7%20LSPosed-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 5.1+ LSPosed" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="License MIT" /></a>
  <a href="https://t.me/xhssavefix"><img src="https://img.shields.io/badge/Telegram-%E7%BA%A2%F0%9F%8D%A0%E7%A7%8D%E5%9C%B0-26A5E4?style=flat-square&logo=telegram&logoColor=white" alt="Telegram" /></a>
</p>

<p>
  <a href="#功能介绍">功能介绍</a> ·
  <a href="#界面预览">界面预览</a> ·
  <a href="#下载与安装">下载与安装</a> ·
  <a href="#设置说明">设置说明</a> ·
  <a href="#常见问题">常见问题</a> ·
  <a href="#原理与构建">原理与构建</a>
</p>

</div>

> 仅供个人学习与研究使用。请尊重原作者版权与平台规则，勿用于侵权或商业用途。

## 功能介绍

- **解除保存限制**：绕过笔记图片、实况照片和视频的「作者已关闭下载」限制，打开新帖子也能直接保存。
- **去掉水印和 AI 标识**：默认开启，保存图片、实况和视频时去掉作者水印与「AI 生成」角标；也可以在设置里关掉，恢复原生行为。
- **CDN 原图 / 原画视频直下**：跳过客户端二次压缩，直接按原始分辨率和格式保存（JPG / PNG / WebP / GIF / HEIC / AVIF）；视频支持原画直下（默认优先 H.265，无流自动回退 H.264），也支持单独保存视频封面原图。
- **评论区存图与表情包**：长按评论即可无水印保存评论区图片和表情包。
- **批量保存**：长按或点分享面板里的「保存图片」，可以直接选多张一起存到相册（竖屏 3 列、横屏 5 列），后台下载不卡界面。
- **实况照片多种导出方式**：支持合成实况、仅保存静态图、仅保存无水印 MP4、或原图 + 视频分别保存。国产机型优先调用系统/厂商 SDK 合成，其他机型自动用 Motion Photo 方案兼容。
- **可选小功能**（默认关闭）：
  - 在禁下载帖子的发帖时间旁显示「⊘禁下载」提示；
  - 保存前检查相册里是不是已经有同一张图或同一个视频，有就跳过，避免重复占空间。
- **贴近小红书原生的界面**：入口直接放在小红书「设置」页顶部，抽屉可下滑关闭，下载进度统一用底部小圆环胶囊显示，并顺手隐藏了原生保存面板里的「微信 分享」按钮。

## 界面预览

| 设置抽屉 | 批量选图 | 实况导出模式 | 下载进度胶囊 |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/settings_drawer.png" width="185" alt="设置抽屉" /> | <img src="docs/screenshots/batch_picker.png" width="185" alt="批量选图" /> | <img src="docs/screenshots/livephoto_modes.png" width="185" alt="实况导出模式" /> | <img src="docs/screenshots/download_capsule.png" width="185" alt="下载进度胶囊" /> |

## 下载与安装

### 下载地址

| 渠道 | 链接 |
| --- | --- |
| **LSPosed 管理器**（推荐） | 模块已上架 [Xposed-Modules-Repo](https://github.com/Xposed-Modules-Repo/com.chekayo.xhssavefix)，可直接更新 |
| **Telegram 群（红🍠种地）** | [t.me/xhssavefix](https://t.me/xhssavefix)（置顶直下、反馈问题） |
| **GitHub Releases** | [releases/latest](https://github.com/haikow/xhs-savefix/releases/latest) |
| **jsDelivr 国内镜像** | [fastly.jsdelivr.net](https://fastly.jsdelivr.net/gh/haikow/xhs-savefix@13-1.4.3/dist/xhs-savefix-1.4.3.apk) ｜ [cdn.jsdelivr.net](https://cdn.jsdelivr.net/gh/haikow/xhs-savefix@13-1.4.3/dist/xhs-savefix-1.4.3.apk) |
| **更新数据 `version.json`** | [jsDelivr](https://fastly.jsdelivr.net/gh/haikow/xhs-savefix@main/version.json) ｜ [GitHub Raw](https://raw.githubusercontent.com/haikow/xhs-savefix/main/version.json) |

### 使用步骤

1. 下载并安装 APK。
2. 在 **LSPosed** 里启用 **XHS SaveFix**，作用域勾选 **小红书（`com.xingin.xhs`）**。
3. **强制停止小红书**，再重新打开。
4. 打开受限笔记，长按图片 / 视频 / 评论即可保存。

> [!IMPORTANT]
> 每次更新模块后，一定要**强制停止小红书再重开**，不然进程里加载的还是旧版本。

启用成功时，LSPosed 日志里可以看到类似记录：

```text
LSPosedFramework: (com.xingin.xhs)[com.chekayo.xhssavefix] [xhs-savefix] hooked MediaSaveConfig.b() (disableSaveMedia) -> false
```

## 设置说明

打开小红书 **我 → 设置 → 顶部 `XHS SaveFix`** 即可调整，多数开关改完立刻生效：

| 选项 | 默认值 | 作用 |
| --- | :---: | --- |
| 保存模式 | 每次下载时选择 | 每次弹窗询问（CDN 原图 / 原生压缩 JPG、CDN 下载视频 / 原生压缩 MP4），或固定默认方式 |
| 移除水印 | 开启 | 保存图片、实况与视频时去除作者水印和 AI 标签 |
| 实况照片导出格式 | 合成实况照片 | 可切换为仅静态原图、仅无水印 MP4、或原图 + 视频双存 |
| 视频直下优先 H.265 原画 | 开启 | 同分辨率下优先下载 H.265 / HDR 流，失败自动回退 H.264 |
| 跳过已保存的相同图片/视频 | 关闭 | 保存前比对本地相册，已有相同文件就跳过；未授权相册时正常下载 |
| 显示「⊘禁下载」标签 | 关闭 | 在作者关闭下载的帖子时间旁显示提示 |
| 检查更新 | 自动 | 打开主页时自动检查新版本（走多路国内镜像），也可手动点开检查 |

## 常见问题

**Q：更新模块后功能没变化？**
强制停止小红书再打开即可。LSPosed 模块只有在宿主进程重启后才会重新注入。

**Q：支持哪些小红书版本和系统？**
Android 5.1+（需要 Root + LSPosed 或兼容框架）。已实测小红书 **9.33.4 / 9.54.1 / 9.56.0 / 9.60.1 / 9.61.0**；遇到更新版本时模块会自动在后台扫描适配一次并缓存结果。

**Q：实况照片支持哪些手机？**
优先复用小红书自带的厂商 SDK（vivo / iQOO、小米 / Redmi / POCO、华为、OPPO / 一加 / 真我、荣耀、魅族等），其他机型会自动回退 Google Motion Photo 格式。

**Q：开了「跳过已保存的相同图片/视频」，但没有相册读取权限会卡住吗？**
不会。没有权限或查询出错时会直接继续正常下载。

**Q：会修改账号或上传数据吗？**
不会。只在本地设备进程内解除客户端限制和直下公开 CDN 资源，不修改服务器数据，也不涉及账号信息；仅在检查更新时会请求仓库的 `version.json`。

## 原理与构建

对逆向过程、混淆适配和实现细节感兴趣，可以直接看 **[逆向分析与思路.md](逆向分析与思路.md)**。

### 自行构建

需要 JDK 11+ 和 Android SDK（`build-tools` + 任意 platform 的 `android.jar`）。纯 Java 编写，没有 native 库或第三方依赖：

```bash
ANDROID_HOME=~/Android/Sdk ./build.sh
# 产物: xhs-savefix.apk
```

<details>
<summary>查看源码文件说明</summary>

| 文件 | 作用 |
| --- | --- |
| [`XhsSaveFix.java`](app/src/main/java/com/chekayo/xhssavefix/XhsSaveFix.java) | 主入口：解除保存限制、去水印、图片/视频/封面/评论区下载、去重与标签 |
| [`UpdatePrompt.java`](app/src/main/java/com/chekayo/xhssavefix/UpdatePrompt.java) | 设置页顶部入口、设置抽屉、配置读写与更新检查 |
| [`BatchImagePicker.java`](app/src/main/java/com/chekayo/xhssavefix/BatchImagePicker.java) | 底部抽屉手势、批量选图界面与下载调度 |
| [`BatchSaveProgress.java`](app/src/main/java/com/chekayo/xhssavefix/BatchSaveProgress.java) | 底部圆环进度胶囊、Toast 回退与通知栏进度 |
| [`LivePhotoMuxer.java`](app/src/main/java/com/chekayo/xhssavefix/LivePhotoMuxer.java) | 实况照片合成、H.265/H.264 排序与流式写入相册 |
| [`DexAutoAdapter.java`](app/src/main/java/com/chekayo/xhssavefix/DexAutoAdapter.java) | 纯 Java DEX 索引自动适配与本地缓存 |

</details>

## 贡献者

- **[@haikow](https://github.com/haikow)**：项目发起与维护
- **[@wuhutakeoffyoo](https://github.com/wuhutakeoffyoo)**：9.56.0 ~ 9.61.0 适配、CDN 原图/视频直下、批量保存、实况四模式、评论区存图、视频封面、原生设置卡片与进度胶囊、去重、`⊘禁下载` 标签、自动混淆适配、模块图标与稳定性修复（[#5](https://github.com/haikow/xhs-savefix/pull/5)、[#6](https://github.com/haikow/xhs-savefix/pull/6)、[#8](https://github.com/haikow/xhs-savefix/pull/8)、[#11](https://github.com/haikow/xhs-savefix/pull/11)、[#12](https://github.com/haikow/xhs-savefix/pull/12)、[#13](https://github.com/haikow/xhs-savefix/pull/13)、[#14](https://github.com/haikow/xhs-savefix/pull/14)）
- **[@asdukw](https://github.com/asdukw)**：修复模块版本号读取并补齐构建一致性校验（[#7](https://github.com/haikow/xhs-savefix/pull/7)）

<p align="center">
  <a href="https://github.com/haikow" title="haikow"><img src="https://avatars.githubusercontent.com/u/22428382?s=96&v=4" width="48" height="48" alt="@haikow" /></a>&nbsp;&nbsp;
  <a href="https://github.com/wuhutakeoffyoo" title="wuhutakeoffyoo"><img src="https://avatars.githubusercontent.com/u/154216950?s=96&v=4" width="48" height="48" alt="@wuhutakeoffyoo" /></a>&nbsp;&nbsp;
  <a href="https://github.com/asdukw" title="asdukw"><img src="https://avatars.githubusercontent.com/u/113411984?s=96&v=4" width="48" height="48" alt="@asdukw" /></a>
</p>

## 赞赏

觉得好用的话，欢迎请作者喝杯咖啡 ☕

<p align="center">
  <img src="images/reward.png" alt="微信赞赏码" width="220" />
</p>

## 免责声明

本项目为逆向学习产物，仅在使用者自有设备上解除客户端 UI 限制，不修改、不访问小红书服务器，不涉及账号或数据破解。是否保存、如何使用所保存的内容由使用者自行承担法律与道德责任，作者不对任何滥用负责。

## License

[MIT](LICENSE)
