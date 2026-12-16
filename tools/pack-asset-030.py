#!/usr/bin/env python
"""把 0.3.0 的 node_modules 打成一个精简的 tar.gz，供 Android APK 的 assets 使用。

0.3.0 的依赖是 hoisted 的，所以结构是：
    <根>/app/node_modules/@deepseek-ai/dsh/lib/bin.js
    <根>/app/node_modules/<其他依赖>...
这样 dsh 的 bin.js 往上层找 node_modules 就能找到依赖。

排除：文档、source map、非安卓平台的原生预编译、以及用不到的大件。
"""
import gzip
import os
import sys
import tarfile

SRC = sys.argv[1] if len(sys.argv) > 1 else r'D:\ds\work\android\dsh-030\node_modules'
OUT = r'D:\ds\work\android\dsh-app\app\src\main\assets\dsh-asset.tgz'

# 目录名命中就整棵跳过
# 注意：不能按名字砍 doc/docs/test —— 有些包的运行时文件就在 dist/doc/ 里（yaml 就是）
EXCLUDE_DIR_NAMES = {
    '__tests__', '.github', '.git', 'coverage',
    'sherpa-onnx-win-x64', 'sherpa-onnx-darwin-arm64', 'sherpa-onnx-darwin-x64',
    'sherpa-onnx-linux-x64', 'sherpa-onnx-linux-arm64',
    '@img/sharp-win32-x64', '@img/sharp-darwin-arm64', '@img/sharp-darwin-x64',
    'libreoffice-kit-wasm',
}
# 路径片段命中就跳过（平台专属预编译）
EXCLUDE_PATH_PARTS = [
    'prebuilds/darwin', 'prebuilds/win32',
    'node-addon-require-builtin-win32',
    'node-addon-require-builtin-linux',
    'node-addon-require-builtin-darwin',
    '.ninja', 'CMakeFiles',
]
# 后缀跳过
EXCLUDE_SUFFIX = ('.map', '.md', '.markdown', '.ts', '.tsx', '.d.ts.map')


def keep(rel_parts, name):
    if name in EXCLUDE_DIR_NAMES:
        return False
    rel = '/'.join(rel_parts + [name])
    low = rel.lower()
    for part in EXCLUDE_PATH_PARTS:
        if part.lower() in low:
            return False
    if name.lower().endswith(EXCLUDE_SUFFIX):
        return False
    return True


def main():
    if not os.path.isdir(SRC):
        sys.exit(f'缺源目录 {SRC}')

    total_in = total_out = 0
    count = 0
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with tarfile.open(OUT, 'w:gz', compresslevel=6) as tar:
        for dirpath, dirnames, filenames in os.walk(SRC):
            rel_dir = os.path.relpath(dirpath, SRC)
            parts = [] if rel_dir == '.' else rel_dir.split(os.sep)
            dirnames[:] = [d for d in sorted(dirnames) if keep(parts, d)]
            for fn in sorted(filenames):
                if not keep(parts, fn):
                    continue
                full = os.path.join(dirpath, fn)
                if os.path.islink(full):
                    continue
                try:
                    size = os.path.getsize(full)
                except OSError:
                    continue
                arc = os.path.join('app', 'node_modules', *parts, fn).replace('\\', '/')
                tar.add(full, arcname=arc, recursive=False)
                total_in += size
                count += 1
                if count % 5000 == 0:
                    print(f'    {count} 个文件, 原始 {total_in/1048576:.0f} MB', flush=True)

    total_out = os.path.getsize(OUT)
    print(f'\n  打包完成: {count} 个文件')
    print(f'  原始 {total_in/1048576:.0f} MB -> 压缩 {total_out/1048576:.0f} MB')
    print(f'  输出 {OUT}')


if __name__ == '__main__':
    main()
