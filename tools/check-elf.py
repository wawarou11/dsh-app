#!/usr/bin/env python
"""检查 jniLibs 里每个 .so 的 NEEDED / RUNPATH / SONAME（ELF64 小端）。

只用程序头定位 .dynamic 和 .dynstr，不依赖节表，也不依赖外部工具。
"""
import os
import struct
import sys

DEFAULT_DIR = r'D:\ds\work\android\dsh-app\app\src\main\jniLibs\arm64-v8a'


def read_elf(path):
    data = open(path, 'rb').read()
    if data[:4] != b'\x7fELF' or data[4] != 2:
        raise ValueError('不是 ELF64: ' + path)
    e_phoff, = struct.unpack_from('<Q', data, 0x20)
    e_phentsize, = struct.unpack_from('<H', data, 0x36)
    e_phnum, = struct.unpack_from('<H', data, 0x38)
    loads = []
    dyn = None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _flags, p_offset, p_vaddr, _paddr, p_filesz = struct.unpack_from(
            '<IIQQQQ', data, off)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dyn = (p_offset, p_filesz)
    return data, loads, dyn


def dynamic_strings(path):
    data, loads, dyn = read_elf(path)
    if not dyn:
        return None
    # 先扫一遍拿到 DT_STRTAB
    strtab_addr = None
    pos = dyn[0]
    end = dyn[0] + dyn[1]
    while pos < end:
        tag, val = struct.unpack_from('<qQ', data, pos)
        if tag == 0:
            break
        if tag == 5:
            strtab_addr = val
            break
        pos += 16
    if strtab_addr is None:
        return None
    strtab_off = None
    for vaddr, offset, filesz in loads:
        if vaddr <= strtab_addr < vaddr + filesz:
            strtab_off = offset + (strtab_addr - vaddr)
            break
    if strtab_off is None:
        return None

    out = {'needed': [], 'rpath': [], 'runpath': [], 'soname': []}
    names = {1: 'needed', 15: 'rpath', 29: 'runpath', 14: 'soname'}
    pos = dyn[0]
    end = dyn[0] + dyn[1]
    while pos < end:
        tag, val = struct.unpack_from('<qQ', data, pos)
        if tag == 0:
            break
        if tag in names:
            e = data.find(b'\x00', strtab_off + val)
            out[names[tag]].append(data[strtab_off + val:e].decode('utf-8', 'replace'))
        pos += 16
    return out


def main():
    d = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_DIR
    for name in sorted(os.listdir(d)):
        if not name.endswith('.so'):
            continue
        p = os.path.join(d, name)
        try:
            s = dynamic_strings(p)
        except Exception as ex:
            print('%-26s 读不了: %s' % (name, ex))
            continue
        if s is None:
            print('%-26s 解析不出' % name)
            continue
        rp = s['runpath'] + s['rpath']
        print('%-26s rpath=%-28s needed=%s' % (name, ','.join(rp) or '-', ','.join(s['needed'])))


if __name__ == '__main__':
    main()
