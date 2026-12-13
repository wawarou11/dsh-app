#!/usr/bin/env python
"""把 Termux 的 node + 依赖库整理成 Android jniLibs 能用的形式。

背景（见 docs/how-it-works.md 第 2 节）：
  · Android 10+ 只允许在 lib/（nativeLibraryDir）里执行二进制
  · jniLibs 只收 lib*.so 命名的文件
  · 但 node 的 DT_NEEDED 里写的是 libz.so.1 / libcrypto.so.3 这种带版本号的名字
所以：文件改名 + 把 ELF 里的引用一起改掉。

用法：
  python tools/prepare-native.py --src build-input --out app/src/main/jniLibs/arm64-v8a

输入目录结构：
  build-input/
    node/node               Termux 里 $PREFIX/bin/node（已 patchelf 过 rpath）
    lib/libz.so.1           需要的依赖库，原样拷过来即可
    lib/libcrypto.so.3
    ...
"""
import argparse
import os
import shutil
import struct
import sys

# 旧名 -> 新名（新名字必须仍是合法 soname，Android 才认）
RENAME = {
    'libz.so.1': 'libz.so',
    'libcrypto.so.3': 'libcrypto.so',
    'libssl.so.3': 'libssl.so',
    'libicui18n.so.79': 'libicui18n.so',
    'libicuuc.so.79': 'libicuuc.so',
    'libicudata.so.79': 'libicudata.so',
}


def read_elf(path):
    with open(path, 'rb') as f:
        data = bytearray(f.read())
    if data[:4] != b'\x7fELF':
        raise ValueError(f'{path} 不是 ELF')
    if data[4] != 2:
        raise ValueError(f'{path} 不是 64 位 ELF')
    return data


def find_strtab(data):
    """定位 .dynstr 的文件偏移（通过 PT_LOAD 把虚拟地址换算成偏移）。"""
    e_shoff, = struct.unpack_from('<Q', data, 0x28)
    e_shentsize, = struct.unpack_from('<H', data, 0x3A)
    e_shnum, = struct.unpack_from('<H', data, 0x3C)

    dyn_offset = dyn_size = None
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_type, = struct.unpack_from('<I', data, off + 4)
        sh_offset, sh_size = struct.unpack_from('<QQ', data, off + 24)
        if sh_type == 6:  # SHT_DYNAMIC
            dyn_offset, dyn_size = sh_offset, sh_size
            break
    if dyn_offset is None:
        return None

    strtab_addr = None
    pos = dyn_offset
    while pos < dyn_offset + dyn_size:
        d_tag, d_val = struct.unpack_from('<qQ', data, pos)
        if d_tag == 0:  # DT_NULL
            break
        if d_tag == 5:  # DT_STRTAB
            strtab_addr = d_val
        pos += 16
    if strtab_addr is None:
        return None

    e_phoff, = struct.unpack_from('<Q', data, 0x20)
    e_phentsize, = struct.unpack_from('<H', data, 0x36)
    e_phnum, = struct.unpack_from('<H', data, 0x38)
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz = struct.unpack_from(
            '<IIQQQQ', data, off)
        if p_type != 1:  # PT_LOAD
            continue
        if p_vaddr <= strtab_addr < p_vaddr + p_filesz:
            return p_offset + (strtab_addr - p_vaddr)
    return None


def patch_dynstr(data, mapping):
    """把 .dynstr 里的旧 soname 原地改写成新名字（变短的部分补 \\0）。"""
    base = find_strtab(data)
    if base is None:
        return data, 0

    changed = 0
    for old, new in mapping.items():
        needle = old.encode() + b'\x00'
        if len(new) + 1 > len(needle):
            raise ValueError(f'{new} 比 {old} 长，不能原地替换')
        replacement = new.encode() + b'\x00' * (len(needle) - len(new))
        cursor = base
        while True:
            idx = data.find(needle, cursor)
            if idx < 0:
                break
            data[idx:idx + len(needle)] = replacement
            changed += 1
            cursor = idx + len(needle)
    return data, changed


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--src', default='build-input', help='输入目录（含 node/ 与 lib/）')
    ap.add_argument('--out', default='app/src/main/jniLibs/arm64-v8a', help='输出目录')
    args = ap.parse_args()

    src, out = args.src, args.out
    if not os.path.isdir(src):
        sys.exit(f'找不到输入目录：{src}（先按 docs/build-asset.md 准备）')
    os.makedirs(out, exist_ok=True)

    node = os.path.join(src, 'node', 'node')
    if not os.path.exists(node):
        sys.exit(f'找不到 node：{node}')
    dst_node = os.path.join(out, 'libnode.so')
    shutil.copyfile(node, dst_node)
    os.chmod(dst_node, 0o755)
    print(f'[node] -> libnode.so  {os.path.getsize(dst_node) / 1048576:.1f} MB')

    lib_dir = os.path.join(src, 'lib')
    if os.path.isdir(lib_dir):
        for name in sorted(os.listdir(lib_dir)):
            new = RENAME.get(name, name)
            if not new.startswith('lib') or not new.endswith('.so'):
                print(f'[skip] {name}（不是 .so）')
                continue
            dst = os.path.join(out, new)
            shutil.copyfile(os.path.join(lib_dir, name), dst)
            os.chmod(dst, 0o755)
            print(f'[lib ] {name} -> {new}')

    print('\n改写 DT_NEEDED 引用：')
    for name in sorted(os.listdir(out)):
        p = os.path.join(out, name)
        data = read_elf(p)
        patched, n = patch_dynstr(data, RENAME)
        if n:
            with open(p, 'wb') as f:
                f.write(patched)
        print(f'  {name}: {n} 处')

    print('\n校验：')
    bad = 0
    for name in sorted(os.listdir(out)):
        text = bytes(read_elf(os.path.join(out, name)))
        left = [o for o in RENAME if (o.encode() + b'\x00') in text]
        if left:
            print(f'  ✗ {name} 仍残留 {left}')
            bad += 1
        else:
            print(f'  ✓ {name}')
    print(f'\n输出目录：{out}')
    if bad:
        sys.exit(1)


if __name__ == '__main__':
    main()
