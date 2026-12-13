# 原理：为什么这样能跑起来

按"从哪来 → 遇到什么 → 怎么解"的顺序记一遍，方便以后升级 DSH 时对照。

## 1. Node 从哪来

没有官方的 "Node.js for Android" 发行版：

- Termux 的 `nodejs-lts` 是为 Android 编译的，**但路径写死**成 `$PREFIX`
- 官方 nodejs.org 只发 glibc 的 linux-arm64，Android 是 bionic，跑不了
- `nodejs-mobile` 只到 Node 18，DSH 要求 ≥ 24.9

所以用的是 Termux 版，然后**改造成可搬的**：

```bash
patchelf --set-rpath '$ORIGIN/../lib' node     # 或直接 $ORIGIN
```

再看它需要什么：

```bash
readelf -d node | grep NEEDED
```

得到：`libz libcares libsqlite3 libcrypto libssl libicui18n libicuuc libicudata libc++_shared`
（`libc/libm/libdl` 是系统自带的，不用带）

## 2. 为什么要改名成 lib*.so

两个限制叠在一起：

1. Android 10+ 不允许在应用私有目录执行二进制
2. 但 `lib/`（nativeLibraryDir）里的文件可以执行

而 `jniLibs` 只收符合 `lib*.so` 命名的文件。

所以：`node → libnode.so`，`libz.so.1 → libz.so`，`libcrypto.so.3 → libcrypto.so` …

改名的同时必须把 ELF 里引用它们的 `DT_NEEDED` 一起改，否则链接器按旧名字找不到。
`tools/prepare-native.py` 做的就是这件事（直接改 `.dynstr` 段，不依赖 patchelf）。

## 3. require_builtin 为什么必须换掉

DSH 启动时要拿 Node 的内部模块（ESM/CJS 解析器）来做运行时拦截：

```js
const addon = createRequire(import.meta.url)("node-addon-require-builtin");
const esmModule = addon.requireBuiltin("internal/modules/esm/loader");
```

这个原生插件官方只发了 8 个平台的预编译，**没有 android**；
自己编也不现实——它要探测 Node 进程的内部符号，代码里只有 darwin/linux/win32 三套实现。

解法是用 Node 自带的 `--expose-internals`：

```js
const _req = createRequire(import.meta.url);
const esmModule = _req("internal/modules/esm/loader");
```

行为等价，代价是启动参数必须带 `--expose-internals`（见 `DshRuntime.launchOnPort`）。

## 4. flock 为什么必须换掉

`@deepseek-ai/node-addon-system/lib/flock.js` 开头：

```js
if (platform !== 'linux' && platform !== 'darwin') throw ...
```

Termux 里 `process.platform` 是 `"android"`，直接抛错 → 每轮对话都失败。

这个锁的作用是防止多个 dsh 进程同时写坏会话文件。手机上一个 App 只会有一个进程，
所以换成空实现是安全的：

```js
export async function tryLockExclusive(_fd) { return; }
```

## 5. 工作区为什么要用 realpath

`/data/user/0/<pkg>` 和 `/data/data/<pkg>` 是同一个目录的两种写法。
写 `workspace.json` 时如果用 `File.absolutePath`，记下的是前者；
DSH 内部会 realpath 成后者，然后做**字符串比较**，不相等就报：

```
cannot attach session ... its cwd resolves to '/data/data/...'
```

所以写配置时必须用 `File.canonicalPath`。

## 6. 为什么一定要带 CA 证书

Termux 的 node 编译时没把 CA bundle 烤进去，它依赖 `$PREFIX/etc/tls/cert.pem`。
App 里没有这个路径，于是所有 HTTPS 请求失败，表现为：

```
本轮运行失败 DeepSeek Messages transport failed
```

带上 `cacert.pem` 并设置：

```
NODE_EXTRA_CA_CERTS=<files>/cacert.pem
SSL_CERT_FILE=<files>/cacert.pem
```

## 7. 端口占用怎么处理

`dsh web` 默认 3080。手机上如果 Termux 里也跑着一个 dsh，就会 `EADDRINUSE`，
表现为 "required plugins did not activate"。

`DshRuntime` 的做法：从 3080 往上试到 3089，每次从日志里找 `EADDRINUSE` 再换。

## 8. 进程别跟着 Activity 走

第一版把 node 进程挂在 Activity 上，退出再进来要重新起（20–40 秒）。

现在进程由 `DshRuntime` 这个单例持有，Activity 只是"看"它：

```
Running  → 直接加载 url，秒开
Starting → 显示启动页，等它
Failed   → 显示错误 + 设置入口
```
