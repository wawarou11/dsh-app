#!/usr/bin/env python
"""把 adb + 它依赖的库整理进 jniLibs。

和 node / bash 同一套路：
  · 二进制改名成 lib*.so（Android 只允许 lib/ 目录里的文件执行）
  · 版本化 soname 改短（libzstd.so.1 → libzstd.so 等）
  · 把 ELF 里对旧名字的引用一起改掉

注意：本脚本会跳过 jniLibs 里已经有的同名库（libz.so / libc++_shared.so 等，
node 那边已经在用了），但会把引用指向它们。
"""
import os
import re
import shutil
import struct
import sys

SRC = r'D:\ds\work\android\dsh-app\build-input\adb'
OUT = r'D:\ds\work\android\dsh-app\app\src\main\jniLibs\arm64-v8a'

# 输入名 -> jniLibs 文件名
RENAME = {
    'adb': 'libadb.so',
    'libz.so.1': 'libz.so',
    'libzstd.so.1': 'libzstd.so',
}

# 已经在 jniLibs 里的库（node / bash 那批），不要覆盖
ALREADY = {'libz.so', 'libc++_shared.so', 'libiconv.so'}


def find_strtab(data):
    """用程序头定位 .dynstr（adb 系列没节表也能用）。"""
    e_phoff, = struct.unpack_from('<Q', data, 0x20)
    e_phentsize, = struct.unpack_from('<H', data, 0x36)
    e_phnum, = struct.unpack_from('<H', data, 0x38)
    loads, dyn = [], None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _f, p_offset, p_vaddr, _p, p_filesz = struct.unpack_from('<IIQQQQ', data, off)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dyn = (p_offset, p_filesz)
    if dyn is None:
        return None
    strtab_addr = None
    pos, end = dyn
    while pos < end:
        tag, val = struct.unpack_from('<qQ', data, pos)
        if tag == 0:
            break
        if tag == 5:
            strtab_addr = val
        pos += 16
    if strtab_addr is None:
        return None
    for vaddr, offset, filesz in loads:
        if vaddr <= strtab_addr < vaddr + filesz:
            return offset + (strtab_addr - vaddr)
    return None


def patch(path, mapping):
    data = bytearray(open(path, 'rb').read())
    base = find_strtab(data)
    if base is None:
        # 这批量产库的 ELF 头解析不出来（adb 那套编译方式特殊）；
        # 直接在全文里找 "libzstd.so.1\\0" 这种以 NUL 结尾的串替换。
        # 风险：可能改到 .rodata 里的同名字符串，但都是库名，无害。
        changed = 0
        for old_s, new_s in mapping.items():
            needle = old_s.encode() + b'\x00'
            repl = new_s.encode()
            if len(repl) > len(needle) - 1:
                continue
            pad = repl + b'\x00' * (len(needle) - len(repl))
            start = 0
            while True:
                i = data.find(needle, start)
                if i < 0:
                    break
                data[i:i + len(needle)] = pad
                changed += 1
                start = i + len(needle)
        if changed:
            open(path, 'wb').write(data)
        return changed
    changed = 0
    for old, new in mapping.items():
        needle = old.encode() + b'\x00'
        repl = new.encode()
        if len(repl) > len(needle) - 1:
            continue
        pad = repl + b'\x00' * (len(needle) - len(repl))
        cur = base
        while True:
            i = data.find(needle, cur)
            if i < 0:
                break
            data[i:i + len(needle)] = pad
            changed += 1
            cur = i + len(needle)
    if changed:
        open(path, 'wb').write(data)
    return changed


def main():
    if not os.path.isdir(SRC):
        sys.exit(f'缺输入目录 {SRC}')
    os.makedirs(OUT, exist_ok=True)

    mapping = {k: v for k, v in RENAME.items() if k not in ('adb',)}

    copied = 0
    for name in sorted(os.listdir(SRC)):
        src = os.path.join(SRC, name)
        if not os.path.isfile(src):
            continue
        dst_name = RENAME.get(name, name)
        if not (dst_name.endswith('.so')):
            continue
        if dst_name in ALREADY:
            continue
        dst = os.path.join(OUT, dst_name)
        shutil.copyfile(src, dst)
        os.chmod(dst, 0o755)
        n = patch(dst, mapping)
        copied += 1
        if copied % 10 == 0:
            print(f'    已处理 {copied} 个', flush=True)

    print(f'\n  复制并改名 {copied} 个库到 jniLibs')

    # 改引用（包括新拷进来的）
    print('  改写 DT_NEEDED 引用：')
    for name in sorted(os.listdir(OUT)):
        if not name.endswith('.so'):
            continue
        p = os.path.join(OUT, name)
        n = patch(p, mapping)
        if n:
            print(f'      {name}: {n} 处')

    total = sum(os.path.getsize(os.path.join(OUT, f)) for f in os.listdir(OUT))
    print(f'\n  jniLibs 现在 {len(os.listdir(OUT))} 个文件, {total/1048576:.1f} MB')


if __name__ == '__main__':
    main()
