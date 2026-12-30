# XHS SaveFix · 小红书解除「作者关闭保存」+ 去水印

一个极简 LSPosed 模块：解除小红书（`com.xingin.xhs`）笔记图片、实况照片与视频的「作者已关闭下载/保存」限制，支持自定义去水印与 CDN 原图/原画直下，并将设置入口与进度提示统一为贴近原生的 UI 交互。

> 仅供个人学习与逆向研究使用。请尊重原作者版权与平台规则，勿用于侵权或商业用途。

## 原理（一段话）

保存被拦有**两条门**，模块都拆：

1. **旧门**：笔记数据里 `MediaSaveConfig` 的 JSON 字段 **`disable_save: true`** 表示作者关闭了保存。客户端在下载路径（`DownloadController.onDownloadClick`）里检查 getter `b()`，为 `true` 就弹 toast 并 `return`。模块把 `b()` 强制返回 `false`。
2. **新门**（v9.33.x 服务端灰度，[issue #2](../../issues/2)）：笔记详情改为下发权限数组 `[{"reason":"作者已关闭下载权限，无法保存","type":"image_download","enable":false},...]`，模型 `com.xingin.entities.notedetail.FunctionSwitch`（getter `a()`=enable、`c()`=type）。长按面板和分享面板的「保存图片」按 `enable=false` 置灰。模块对 `image_download`/`video_download` 类型把 `a()` 强制返回 `true`（`ShareInfoDetail$Operate` 的 `disable` 同理）。同时通过哨兵对象动态探测各实体类混淆布尔 getter，并在首次进帖详情未返回前为 `NoteFeed.functionSwitch` getter 补齐启用态空窗兜底，消除未缓存帖子首次进帖保存按钮瞬时置灰。

**去水印**：保存时的水印是客户端 `jm7.j.a()` 合成的，受两个服务端字段控制——作者水印看 `MediaSaveConfig.c()`（`disable_watermark`，**true 才是不画**，旧版模块把它强制 `false` 恰恰会把水印画上），「AI生成」标签看 `ImageBean.u()`（`disable_ai`）。模块将去水印封装为 **`移除水印`** 设置开关（**默认开启**），开启时把 `c()` 与 `u()` 恒置 `true`，并绕过实况无水印视频接口；关闭后可恢复宿主原生水印逻辑（早期的 `jm7.j.b()` 兜底因 `u()` 恒 `true` 后已冗余移除）。

**视频保存**：视频还有第三道门——点保存时客户端会请求服务端 `/api/sns/v10/note/video/save`，作者关闭时服务端直接返回 `disable:true` 且不给下载地址。模块平时缓存浏览过的视频播放直链，拦到该接口被拒时改写响应注入直链，让客户端正常下载落盘（详见逆向文档 8.4）。同时，**普通视频帖与图集视频 / 影集帖**均已接入 **CDN 视频直下**（上限 `250 MB`，流式写入 `MediaStore`，失败自动回退原生保存），按钮文案对称统一为 **`CDN下载视频` / `原生压缩MP4`**。

**图片原图直下、批量保存、实况照片与原生化增强**：
- **CDN 原图直下 & 三模式切换**：支持跳过客户端解码 + JPEG 二次压缩，直接拉取原始分辨率与格式（JPG / PNG / WebP / GIF / HEIC / AVIF）写入相册；图片/实况/批量选择器文案对称统一为 **`CDN下载原图` / `原生压缩JPG`**；支持「每次弹窗询问 / 默认 CDN 原图 / 默认原生压缩」三种模式，立即生效无需重启。
- **原生设置页顶部入口 & 底部抽屉化**：移除旧版设置页右下角红色悬浮按钮，将 **`XHS SaveFix`** 作为独立圆角卡片插入小红书原生设置页顶部（复用宿主布局、字体与深浅色配色，纯 Java 自绘线性下载图标）。全部弹窗统一为原生风格底部抽屉，支持跟手下滑与甩动关闭；设置抽屉采用**两段式半展开交互**（默认停在 ~62% 高度并显露下方选项，可继续上滑展开）。
- **全链路统一底部圆环进度胶囊**：将 CDN 保存进度、原生保存底部 snackbar 及居中白色保存吐司全部统一收敛到同一个底部半透明圆环进度胶囊（支持深浅色自适应、时间驱动圆环旋转、下滑/横滑关闭、成功红勾与失败红底兜底），并全局隐藏原生「微信 分享」按钮。
- **长按批量保存与实况照片**：长按面板或分享面板的「保存图片」按钮弹出 3 列缩略图选择器（横屏 5 列），支持后台非阻塞批量保存与通知栏点击直开已保存媒体。实况照片支持图集实况流解析、无水印原始流绕过，优先复用宿主内置厂商实况 SDK（vivo/iQOO、小米/Redmi/POCO、华为、OPPO/一加/真我/荣耀/魅族等），非国产机型自动回退 Google Motion Photo XMP，并采用 **64 KB 流式写入 `MediaStore`** 防大视频 OOM。
- **两项默认关闭的可选增强**：
  - **`显示「⊘禁下载」标签`（默认关闭）**：在作者关闭下载的帖子发帖时间旁标注，兼容 `TextTokenCustomView` 与 `TimeSwitchTextView`，支持 **5 档自适应降级排布**（同行 `⊘作者已关闭下载` → `⊘已关闭下载` → `⊘禁下载` → 仅 `⊘` 图标 → 极端拥挤移至时间行上方完整显示）。
  - **`跳过已保存的相同图片`（默认关闭）**：保存原图前执行 **4KB 零额外 HTTP 快速预检**（复用单次 GET 连接比对 `MediaStore` 文件名、大小与前 4KB）与**单次流式 SHA-256** 兜底；未授权相册或异常时安全放行，命中跳过时提示 `下载成功 / 已跳过下载相册已有图片`。

**更新提示**：打开小红书主页时自动检查更新（5 路国内优先镜像链拉取 `version.json`），有新版本会在顶部弹横幅，也可随时从原生设置页顶部 **`XHS SaveFix`** 卡片打开设置抽屉手动检查更新、切换保存模式与可选开关，点击有新版时唤起多下载源底部抽屉或直达 Release 页面。

完整逆向过程见 **[逆向分析与思路.md](逆向分析与思路.md)**。

## 适用

- 小红书 `com.xingin.xhs`，已在 **v9.33.4 / v9.54.1 / v9.56.0 / v9.60.1 / v9.61.0** 验证。
- 内置纯 Java 轻量 DEX 索引自动适配引擎（[`DexAutoAdapter.java`](app/src/main/java/com/chekayo/xhssavefix/DexAutoAdapter.java)）：已知版本走静态表 `0ms` 生效，遇到未知新版时后台一次性扫描并按 APK 指纹缓存热挂载，零 native 依赖（后期若遇大重构失效的 DexKit 兜底预案见 [逆向分析与思路.md](逆向分析与思路.md) 第 11 节）。
- 仅注入宿主主进程（自动跳过 `:pushservice` 等子进程，零额外开销）。
- 需要 Android + Root + **LSPosed**（或兼容的 Xposed 框架）。
- 小红书带反 Frida（`libmsaoaidsec.so`），外部 Frida 注入会被掐断；但 LSPosed 模块在 App 进程内、以 App 身份运行，过反调试。

## 安装使用

1. 下载安装（任选其一）：
   - **Telegram 官方群（红🍠种地）**：https://t.me/xhssavefix （「更新看这」话题置顶直下 + 问题反馈交流）
   - **LSPosed 管理器**内检查更新（推荐）：模块已上架 [Xposed-Modules-Repo](https://github.com/Xposed-Modules-Repo/com.chekayo.xhssavefix)
   - GitHub Releases：https://github.com/haikow/xhs-savefix/releases/latest
   - **jsDelivr 镜像**（国内直连）：[fastly.jsdelivr.net](https://fastly.jsdelivr.net/gh/haikow/xhs-savefix@9-1.3.1/dist/xhs-savefix-1.3.1.apk) ｜ [cdn.jsdelivr.net](https://cdn.jsdelivr.net/gh/haikow/xhs-savefix@9-1.3.1/dist/xhs-savefix-1.3.1.apk)
   - 更新数据 `version.json`（程序化检查用）：[jsDelivr main](https://fastly.jsdelivr.net/gh/haikow/xhs-savefix@main/version.json) ｜ [GitHub](https://raw.githubusercontent.com/haikow/xhs-savefix/main/version.json)
2. 在 **LSPosed** 中启用 **XHS SaveFix** 模块，作用域勾选 **小红书 `com.xingin.xhs`**。
3. **每次更新模块后必须强制停止小红书再重新打开**，否则新代码不生效（进程里还是旧 hook）。
4. 打开受限笔记 → 长按图片/视频 → 保存到相册。

加载成功时 LSPosed 日志可见：

```
LSPosedFramework: (com.xingin.xhs)[com.chekayo.xhssavefix] [xhs-savefix] hooked MediaSaveConfig.b() (disableSaveMedia) -> false
```

## 自行构建

需要 JDK 11+、Android SDK（build-tools + 一个 platform 的 `android.jar`）。

```bash
ANDROID_HOME=~/Android/Sdk ./build.sh
# 产物: xhs-savefix.apk
```

纯 Java，无 native 依赖。核心源码位于 [`app/src/main/java/com/chekayo/xhssavefix/`](app/src/main/java/com/chekayo/xhssavefix/)：

| 文件 | 职责 |
|---|---|
| [`XhsSaveFix.java`](app/src/main/java/com/chekayo/xhssavefix/XhsSaveFix.java) | 主入口：权限门/去水印 hook、首次进帖空窗兜底、图片/视频 CDN 直下、去重预检、禁下载标签与原生进度/吐司拦截 |
| [`UpdatePrompt.java`](app/src/main/java/com/chekayo/xhssavefix/UpdatePrompt.java) | 原生设置页顶部 `XHS SaveFix` 卡片注入、两段式设置抽屉、开关持久化与 5 路镜像更新检查 |
| [`BatchImagePicker.java`](app/src/main/java/com/chekayo/xhssavefix/BatchImagePicker.java) | 底部抽屉手势容器（`BottomSheetSwipeLayout`）、批量缩略图选择器（6MB `LruCache`）与并发下载调度 |
| [`BatchSaveProgress.java`](app/src/main/java/com/chekayo/xhssavefix/BatchSaveProgress.java) | 统一底部半透明圆环进度胶囊（`RingProgressView`）、成功/失败兜底样式与通知栏进度 |
| [`LivePhotoMuxer.java`](app/src/main/java/com/chekayo/xhssavefix/LivePhotoMuxer.java) | 实况照片厂商 SDK 复用、Motion Photo XMP 回退与 64 KB 流式合成入库 |
| [`DexAutoAdapter.java`](app/src/main/java/com/chekayo/xhssavefix/DexAutoAdapter.java) | 纯 Java 轻量 DEX 索引自动适配引擎（静态快路径 + APK 指纹缓存 + 后台扫描热挂钩） |

## 贡献者

感谢所有为本项目提交适配、新特性与修复的贡献者：

- **[@haikow](https://github.com/haikow)**：项目发起与维护（解除保存限制、去水印、视频保存、楼中楼展开采集与在线更新）
- **[@wuhutakeoffyoo](https://github.com/wuhutakeoffyoo)**：小红书 `9.56.0`（[#5](https://github.com/haikow/xhs-savefix/pull/5)）及 `9.60.1` / `9.61.0` 适配、CDN 原图/原画视频直下与三模式切换、长按批量保存、实况照片无水印流式合成、原生设置页顶部卡片与底部抽屉 UI、全链路统一底部圆环进度胶囊、重复图 4KB 快速跳过、`⊘禁下载` 自适应标签及纯 Java DEX 自动适配引擎（[#6](https://github.com/haikow/xhs-savefix/pull/6)）
- **[@asdukw](https://github.com/asdukw)**：运行时模块版本读取修复与构建期版本号一致性校验（[#7](https://github.com/haikow/xhs-savefix/pull/7)）

<p>
  <a href="https://github.com/haikow" title="haikow"><img src="https://avatars.githubusercontent.com/u/22428382?s=96&v=4" width="52" height="52" alt="@haikow" /></a>&nbsp;&nbsp;
  <a href="https://github.com/wuhutakeoffyoo" title="wuhutakeoffyoo"><img src="https://avatars.githubusercontent.com/u/154216950?s=96&v=4" width="52" height="52" alt="@wuhutakeoffyoo" /></a>&nbsp;&nbsp;
  <a href="https://github.com/asdukw" title="asdukw"><img src="https://avatars.githubusercontent.com/u/113411984?s=96&v=4" width="52" height="52" alt="@asdukw" /></a>
</p>

## 赞赏

如果这个小工具帮到了你，欢迎请作者喝杯咖啡 ☕，非常感谢！

<img src="images/reward.png" alt="微信赞赏码" width="240">

## 免责声明

本项目为逆向学习产物，仅在使用者自有设备上解除客户端 UI 限制，不修改、不访问小红书服务器，不涉及账号或数据破解。是否保存、如何使用所保存的内容由使用者自行承担法律与道德责任，作者不对任何滥用负责。

## License

[MIT](LICENSE)
