# dsh app — 在 Android 上跑 DeepSeek Harness

仓库：<https://github.com/wawarou11/dsh-app>

把 [DeepSeek Harness](https://github.com/deepseek-ai)（下称 DSH）打包成一个可以装在手机上的
独立 App：**不依赖 Termux，不需要 root，不需要另外装运行时**。

装完打开 → 填一次 API key → 就是完整的 DSH 界面（对话、工具、插件、工作区都在）。

## 长什么样

<p align="center">
  <img src="docs/images/1-splash.png" width="260" alt="启动页">
  <img src="docs/images/2-main.png" width="260" alt="主界面">
</p>

> 这是一个**个人自制的第三方封装**，不是 DeepSeek 官方 App。
> 内置的 DSH 代码版权归 DeepSeek，按其开源许可证使用；本仓库只包含"让它能跑在 Android 上"
> 的那部分胶水代码和补丁。详见 [NOTICE](NOTICE)。

## 它是什么

```
APK
├── lib/arm64-v8a/libnode.so        Node 24 运行时（从 Termux 的 node 改造而来）
├── lib/arm64-v8a/lib*.so           它依赖的 9 个动态库
├── assets/dsh-asset.tgz            DSH 本体（精简过，约 127 MB，0.3.0-rc.2）
├── assets/cacert.pem               根证书（Node 不带 CA，没它所有 HTTPS 都失败）
└── classes.dex                     Kotlin：解压、起进程、开 WebView
```

启动流程：

```
解压 assets 到私有目录（首次约 1.5 分钟）
  → 写 ~/.dsh/storages/workspace.json（默认工作区）
  → ProcessBuilder 起 libnode.so --expose-internals dsh/lib/bin.js --profile web
  → 从输出里抓 http://127.0.0.1:<port>/?token=...
  → WebView 打开
```

## 为什么不是"直接把 npm 包装进去"

DSH 只面向 macOS / Linux / Windows。安卓（Termux）上会遇到两个硬问题，本仓库的补丁解决：

| 问题 | 报错 | 处理 |
|---|---|---|
| 原生插件没有 android 预编译版 | `Cannot find module .../require_builtin.node` | 改用 `--expose-internals` 直接 require 内部模块 |
| `flock` 只认 linux/darwin | `flock is not supported on android-arm64` | 换成 JS 空实现（手机单进程，够用） |

另外两个是打包层面的坑：

- **Termux 的 node 路径写死**：用 `patchelf` 把 `RUNPATH` 和 `DT_NEEDED` 改掉，改名成 `lib*.so` 才进得了 `jniLibs`
- **Android 10+ 禁止在应用数据目录执行二进制**：所以 node 必须放在 `lib/`（nativeLibraryDir）里

## 构建

需要：JDK 21、Android SDK（compileSdk 34）、Node.js（脚本用）、Python 3 + Pillow（图标）。

```bash
# 0) 准备 jniLibs：从一台装了 Termux 的环境里取 node 和依赖库
python tools/prepare-native.py --src build-input --out app/src/main/jniLibs

# 1) 准备资源包：见 docs/build-asset.md（在 Termux 里打 tar + 打补丁）
#    产物放到 app/src/main/assets/dsh-asset.tgz

# 2) 签名配置
cp keystore.properties.example keystore.properties   # 填自己的 keystore

# 3) 编译
gradle assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`（约 173 MB）

细节见 [docs/build-asset.md](docs/build-asset.md) 和 [docs/how-it-works.md](docs/how-it-works.md)。

## 跨 App 操作（可选，adb）

App 里自带了 adb 客户端（Termux 的 android-tools，全部库打进 jniLibs）。
开一次无线调试并配对之后，DSH 就能 `adb shell` 操作手机本身
（`input tap`、`uiautomator dump`、`am start` 等），权限与电脑上 `adb shell` 相同（uid 2000）。

步骤（全程在手机上）：

1. 启动页 →「设置（API key）」→「连接本机 adb」
2. 点「打开开发者选项 → 无线调试」，打开无线调试
3. 点「使用配对码配对设备」，记下 **配对端口 + 六位配对码**；主页面还有 **IP 地址和端口**（调试端口）
4. 回 App 填三个框 →「配对并连接」

注意：

- **配对弹窗一关、或切到后台，配对码就失效**（系统行为）。用分屏 / 小窗同时开着
  无线调试和 App 再填，或先用电脑 `adb tcpip 5555` 切到旧 TCP 模式（不需要配对码）
- 无线调试的端口每次重开都会变；`adb mdns services` 可查当前端口
- 配对成功后手机记住 App 的公钥，以后只填调试端口即可
- 也可以不给 App adb 权限——对话、文件、bash 照常可用，只是不能操作别的 App
- 不用时把「无线调试」关掉；重启后 adbd 回到 USB 模式，需要重新打开

## 已知限制

| 限制 | 说明 |
|---|---|
| 只支持 arm64 | 没准备其它架构的 node |
| 已验证 0.3.0-rc.1、0.3.0-rc.2（含命令工具、adb、查余额、账号登录弹窗、图片解析）| DSH 每次升级都要重打补丁 + 重打资源包 |
| 首次启动约 1.5 分钟 | 解压 6.6 万个文件，没做优化 |
| 体积约 168 MB / 占用约 1.6 GB | node（44 MB）+ DSH（127 MB）+ bash + adb + 解压后 |
| 裁掉了 libreoffice 预览 | 省 145 MB，文档预览用不了 |
| 插件 | 纯 JS 插件可用；需要现场编译原生的插件装不上 |
| 只在一台手机和一台平板上验证 | OPPO Android 15（arm64）、OPPO 平板 Android 14（arm64）|

## 我们和别家封装的区别

同类的还有 `dshbox`、`deepseek-harness-android`，它们用的是 **PRoot + 完整 Linux rootfs**。

| | 本仓库 | PRoot 方案 |
|---|---|---|
| 运行时 | Termux 的 node 直接跑 | proot 里跑官方 linux-arm64 构建 |
| 中间层 | 无 | proot |
| 体积 | 173 MB | 38 MB（需联网下载）/ 414 MB（离线）|
| 功能完整度 | 裁过（无文档预览）| 完整 |
| 兼容性 | 只测过一台 | 面更广 |

**取舍很清楚**：这套小、启动快、补丁看得懂；那套功能全、兼容广。

## 许可

本仓库的代码（Kotlin、脚本、文档）为 MIT，版权归 wawarou11 与 dsh app 贡献者。
内置的第三方组件各自的许可证见 [NOTICE](NOTICE)。

## 作者

- **wawarou11** —— 需求、方向、取舍、实测。所有"做不做、怎么取舍"的决定由他拍板。
- **小舵**（DSH 编码会话）—— 代码、补丁、构建脚本、文档。四道坎里那两处
  DSH 补丁（--expose-internals 替代原生加载器、flock 空实现）是它逐行改出来的。

一个人出判断，一个会话出手，坑是一个个一起踩出来的。
