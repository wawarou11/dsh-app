#!/usr/bin/env python
"""把 Termux 的 node + 依赖库整理成 Android jniLibs 能用的形式。

为什么需要改名：Android 的链接器按 DT_NEEDED 里的 soname 去 nativeLibraryDir
找文件，而 jniLibs 只收 `lib*.so`，所以 `libz.so.1` 这种带版本号的名字进不去。
这里把文件改成 `libz.so`，同时把 ELF 里引用它的 soname 一起改成新名字。
"""
import os
import shutil
import struct
import sys

SRC = r'D:\ds\work\android\dsh-app\build-input'
OUT = r'D:\ds\work\android\dsh-app\app\src\main\jniLibs\arm64-v8a'

# 旧名 -> 新名（新名字必须仍然是合法的 soname，Android 才认）
RENAME = {
    'libz.so.1': 'libz.so',
    'libcrypto.so.3': 'libdshcrypt.so',   # 避开系统 /system/lib64/libcrypto.so（BoringSSL）
    'libssl.so.3': 'libdsl.so',           # 同上，避开系统 libssl.so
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
        raise ValueError('只支持 64 位')
    return data


def patch_dynstr(data, mapping):
    """把 .dynstr 段里出现的旧 soname 改写成新名字（原地，变短的补 \\0）。"""
    # ELF64 header
    e_shoff, = struct.unpack_from('<Q', data, 0x28)
    e_shentsize, = struct.unpack_from('<H', data, 0x3A)
    e_shnum, = struct.unpack_from('<H', data, 0x3C)
    e_shstrndx, = struct.unpack_from('<H', data, 0x3E)

    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size = struct.unpack_from('<IIQQQQ', data, off)
        sections.append({'type': sh_type, 'offset': sh_offset, 'size': sh_size})

    # SHT_DYNAMIC = 6, 它指向的 strtab 就是 dynstr
    dyn = [s for s in sections if s['type'] == 6]
    if not dyn:
        return data, 0
    dyn = dyn[0]

    # .dynamic 里的 DT_STRTAB(5) 给出 dynstr 的虚拟地址，需要换算成文件偏移
    strtab_addr = None
    pos = dyn['offset']
    while pos < dyn['offset'] + dyn['size']:
        d_tag, d_val = struct.unpack_from('<qQ', data, pos)
        if d_tag == 0:  # DT_NULL
            break
        if d_tag == 5:  # DT_STRTAB
            strtab_addr = d_val
        pos += 16

    if strtab_addr is None:
        return data, 0

    # 找包含该虚拟地址的 section，换算文件偏移
    strtab_off = None
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_addr, sh_offset, sh_size = struct.unpack_from('<QQQ', data, off + 16)[0], None, None
    # 简化：用 program headers 换算
    e_phoff, = struct.unpack_from('<Q', data, 0x20)
    e_phentsize, = struct.unpack_from('<H', data, 0x36)
    e_phnum, = struct.unpack_from('<H', data, 0x38)
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz = struct.unpack_from('<IIQQQQ', data, off)
        if p_type != 1:  # PT_LOAD
            continue
        if p_vaddr <= strtab_addr < p_vaddr + p_filesz:
            strtab_off = p_offset + (strtab_addr - p_vaddr)
            break

    if strtab_off is None:
        return data, 0

    changed = 0
    for old, new in mapping.items():
        needle = old.encode() + b'\x00'
        if len(new) + 1 > len(needle):
            raise ValueError(f'{new} 比 {old} 长，不能原地替换')
        replacement = new.encode() + b'\x00' * (len(needle) - len(new))
        # 每次都从 dynstr 起点找：同一个 soname 可能在 DT_NEEDED 和 DT_SONAME 里各出现一次
        cursor = strtab_off
        while True:
            idx = data.find(needle, cursor)
            if idx < 0:
                break
            data[idx:idx + len(needle)] = replacement
            changed += 1
            cursor = idx + len(needle)
    return data, changed


def main():
    if not os.path.isdir(SRC):
        sys.exit(f'找不到输入目录：{SRC}')
    os.makedirs(OUT, exist_ok=True)

    # node -> libnode.so
    src_node = os.path.join(SRC, 'node', 'node')
    out_node = os.path.join(OUT, 'libnode.so')
    shutil.copyfile(src_node, out_node)
    os.chmod(out_node, 0o755)
    print(f'[node] {os.path.getsize(out_node) / 1048576:.1f} MB -> libnode.so')

    # 依赖库
    lib_dir = os.path.join(SRC, 'lib')
    for name in sorted(os.listdir(lib_dir)):
        new = RENAME.get(name, name)
        dst = os.path.join(OUT, new)
        shutil.copyfile(os.path.join(lib_dir, name), dst)
        os.chmod(dst, 0o755)
        print(f'[lib ] {name} -> {new}')

    # 所有 ELF 里的 soname 引用一起改
    print('\n改写 DT_NEEDED 引用：')
    for name in sorted(os.listdir(OUT)):
        path = os.path.join(OUT, name)
        data = read_elf(path)
        patched, count = patch_dynstr(data, RENAME)
        if count:
            with open(path, 'wb') as f:
                f.write(patched)
        print(f'  {name}: {count} 处')

    # 校验
    print('\n校验 DT_NEEDED：')
    for name in sorted(os.listdir(OUT)):
        data = read_elf(os.path.join(OUT, name))
        text = bytes(data)
        needed = [old for old in RENAME if (old.encode() + b'\x00') in text]
        if needed:
            print(f'  ✗ {name} 还残留 {needed}')
        else:
            print(f'  ✓ {name}')
    print(f'\njniLibs 输出目录：{OUT}')


if __name__ == '__main__':
    main()
