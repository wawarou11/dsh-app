# 打包 DSH 资源（在 Termux 里执行）

APK 里的 `assets/dsh-asset.tgz` 是精简过的 DSH，**不按原样打包**（原样 1.1 GB）。
这里记录怎么生成它，以及为什么要裁。

## 前提

- 一台装了 Termux 的 Android 手机（arm64）
- Termux 里已经装好 DSH 并打过补丁（用本仓库的 `tools/apply-patches.mjs`）

## 一、裁掉大件

实测各部分体积（DSH 0.2.2-rc.5）：

```
node_modules 总计       1.1 GB
  @deepseek-ai/libreoffice-kit-wasm   145 MB   ← 文档预览用的 wasm，砍掉
  docs                                 7.4 MB  ← 文档，砍掉
  各包里的 *.map                       若干     ← source map，砍掉
  非 android 的原生预编译                         ← 砍掉
```

## 二、打 tar

```bash
cd $PREFIX/lib/node_modules
tar czf ~/dsh-asset.tgz \
  --exclude='*libreoffice-kit-wasm*' \
  --exclude='*/docs/*' \
  --exclude='*.map' \
  --exclude='*node-pty/prebuilds/win32*' \
  --exclude='*node-pty/prebuilds/darwin*' \
  --exclude='*frame-forwarding/prebuilds/win32*' \
  --exclude='*frame-forwarding/prebuilds/darwin*' \
  --exclude='*/CMakeFiles/*' \
  --exclude='*.ninja*' \
  @deepseek-ai/dsh
```

结果约 **138 MB**（压缩后）。

## 三、确认补丁已在包里

打 tar **之前**就要把补丁打上（补丁改的是包内文件）：

```bash
node tools/apply-patches.mjs --root $PREFIX/lib/node_modules/@deepseek-ai/dsh
```

两处补丁：

1. `node_modules/@deepseek-ai/dsh-app-boot/lib/index.js`
   `internalModules()` 里把 `addon.requireBuiltin("internal/...")` 换成
   `createRequire(import.meta.url)("internal/...")`
2. `node_modules/@deepseek-ai/node-addon-system/lib/flock.js`
   整个文件换成 `export async function tryLockExclusive(_fd) { return; }`

## 四、取到开发机

```bash
adb exec-out run-as com.termux cat /data/data/com.termux/files/home/dsh-asset.tgz > dsh-asset.tgz
```

放到 `app/src/main/assets/dsh-asset.tgz`。

> 注意：别用 PowerShell 的 `>` 重定向，会把二进制当文本处理而损坏。
> 用 `cmd /c "adb exec-out ... > file"`，或者 `adb pull`（先拷到 /sdcard）。

## 五、根证书

```bash
adb exec-out run-as com.termux cat /data/data/com.termux/files/usr/etc/tls/cert.pem \
  > app/src/main/assets/cacert.pem
```

Termux 的 node 没有内置 CA，不带上这个文件，App 里所有 HTTPS 请求都会 `transport failed`。

## 为什么不在 App 里现下载

第一版试过：首次启动下载 138 MB，慢、容易中断、还要处理断点续传。
打进 assets 后安装即完整，代价是 APK 变大。

## 0.3.0 的变化（2026-12-13 实测）

0.3.0 把依赖从 `dsh/node_modules/` 提到了顶层 `node_modules/`（hoisted），
所以资源包结构变成：

```
dsh/app/node_modules/@deepseek-ai/dsh/lib/bin.js
dsh/app/node_modules/<其它依赖>
```

App 侧靠 `DshRuntime.findBinJs()` 同时认两种布局；APK 版本号变化时
（`.asset-version` 标记）会自动删掉旧运行环境重新解压。

**裁剪规则必须改**：0.2.2 时我按目录名砍了 `docs` / `doc` / `test`，
0.3.0 里 `yaml` 包的运行时文件就在 `dist/doc/` 下，砍了就报：

```
code: 'MODULE_NOT_FOUND',
requireStack: [.../node_modules/yaml/dist/compose/composer.js]
```

现在只排除 `__tests__`、`.github`、`.git`、`coverage`、平台专属预编译、
`*.map` / `*.md` / `*.ts` / `*.d.ts.map`。脚本见 `tools/pack-asset-030.py`。

体积：455 MB 原始 → 391 MB 裁剪后 → 126 MB 压缩（0.2.2 是 138 MB）。