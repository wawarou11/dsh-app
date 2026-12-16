#!/usr/bin/env python
"""把 Termux 的 bash 和它依赖的库整理进 jniLibs。

为什么：DSH 的 shell 工具固定调用 `bash`，Android 系统里只有 `sh`（mksh）。
所以要么给个空壳，要么真把 bash 带上。这里带真的。

做法和 node 一样：
  · 二进制改名成 lib*.so（Android 只允许 lib/ 目录里的文件执行）
  · 抹掉写死的 Termux 路径（RUNPATH 改成 $ORIGIN）
  · 版本化 soname 改短（libreadline.so.8 → libreadline.so）
"""
import os
import shutil
import struct
import sys

SRC = r'D:\ds\work\android\dsh-app\build-input\bash'
OUT = r'D:\ds\work\android\dsh-app\app\src\main\jniLibs\arm64-v8a'

RENAME = {
    'bash': 'libbash.so',
    'libreadline.so.8': 'libreadline.so',
    'libncursesw.so.6': 'libncursesw.so',
}

# 要抹掉的写死前缀（Termux 的库目录）
TERMUX_LIB = b'/data/data/com.termux/files/usr/lib\x00'
REPLACE_WITH = b'$ORIGIN' + b'\x00'


def read_elf(path):
    data = bytearray(open(path, 'rb').read())
    if data[:4] != b'\x7fELF' or data[4] != 2:
        raise ValueError(f'{path} 不是 64 位 ELF')
    return data


def find_strtab(data):
    """通过程序头里 PT_DYNAMIC 找到 .dynstr 的文件偏移。
    bash 的节头被裁过，不能依赖节表。"""
    e_phoff, = struct.unpack_from('<Q', data, 0x20)
    e_phentsize, = struct.unpack_from('<H', data, 0x36)
    e_phnum, = struct.unpack_from('<H', data, 0x38)

    loads = []
    dyn = None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz = struct.unpack_from(
            '<IIQQQQ', data, off)
        if p_type == 1:          # PT_LOAD
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:        # PT_DYNAMIC
            dyn = (p_offset, p_filesz)
    if dyn is None:
        return None

    strtab_addr = None
    pos, size = dyn
    end = pos + size
    while pos < end:
        tag, val = struct.unpack_from('<qQ', data, pos)
        if tag == 0:
            break
        if tag == 5:             # DT_STRTAB
            strtab_addr = val
        pos += 16
    if strtab_addr is None:
        return None

    for vaddr, offset, filesz in loads:
        if vaddr <= strtab_addr < vaddr + filesz:
            return offset + (strtab_addr - vaddr)
    return None

def patch(path, mapping):
    data = read_elf(path)
    base = find_strtab(data)
    if base is None:
        return 0
    changed = 0
    for old, new in mapping.items():
        needle = old + b'\x00' if isinstance(old, bytes) else old.encode() + b'\x00'
        repl = new if isinstance(new, bytes) else new.encode()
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

    for name in sorted(os.listdir(SRC)):
        src = os.path.join(SRC, name)
        dst_name = RENAME.get(name, name)
        if not dst_name.startswith('lib') or not dst_name.endswith('.so'):
            continue
        dst = os.path.join(OUT, dst_name)
        shutil.copyfile(src, dst)
        os.chmod(dst, 0o755)
        n = patch(dst, {TERMUX_LIB: REPLACE_WITH, **{k: v for k, v in RENAME.items() if k != 'bash'}})
        print(f'  {name:26s} -> {dst_name:20s} 改 {n} 处')

    # 校验
    print('\n  校验：')
    for name in sorted(os.listdir(OUT)):
        data = open(os.path.join(OUT, name), 'rb').read()
        bad = b'/data/data/com.termux' in data
        ver = any(k in data for k in (b'libreadline.so.8\x00', b'libncursesw.so.6\x00'))
        if bad or ver:
            print(f'    ✗ {name} 仍残留绝对路径或版本名')
    print('    完成')


if __name__ == '__main__':
    main()
