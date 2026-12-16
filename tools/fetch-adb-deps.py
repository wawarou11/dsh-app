#!/usr/bin/env python
"""从 Termux 里把 adb 和它整棵依赖树抓下来。

思路：拿到 adb 的 NEEDED，逐个去 Termux 的 /usr/lib 里取；
新取到的库再解析 NEEDED，直到闭包完整（系统库 libc/liblog 等跳过）。
"""
import os
import re
import struct
import subprocess
import sys

ADB = r'D:\Android\sdk\platform-tools\adb.exe'
SERIAL = os.environ.get('ADB_SERIAL', '')  # 设备序列号，用环境变量传
TERMUX_LIB = '/data/data/com.termux/files/usr/lib'
OUT = r'D:\ds\work\android\dsh-app\build-input\adb'
SYSTEM_LIBS = {
    'libc.so', 'libm.so', 'libdl.so', 'liblog.so', 'libandroid.so',
    'libz.so', 'libstdc++.so', 'libm.so.6',
}


def pull(remote, local):
    """把 Termux 里的文件拉到本地：adb exec-out 的 stdout 直接写文件句柄。"""
    os.makedirs(os.path.dirname(local), exist_ok=True)
    tmp = local + '.part'
    with open(tmp, 'wb') as fh:
        subprocess.run(
            [ADB, '-s', SERIAL, 'exec-out', 'run-as', 'com.termux', 'cat', remote],
            stdout=fh, stderr=subprocess.DEVNULL,
        )
    if os.path.exists(tmp) and os.path.getsize(tmp) > 1024:
        os.replace(tmp, local)
        return os.path.getsize(local)
    if os.path.exists(tmp):
        os.remove(tmp)
    return 0

def needed(path):
    data = open(path, 'rb').read()
    if data[:4] != b'\x7fELF':
        return []
    e_phoff, = struct.unpack_from('<Q', data, 0x20)
    e_phentsize, = struct.unpack_from('<H', data, 0x36)
    e_phnum, = struct.unpack_from('<H', data, 0x38)
    loads, dyn = [], None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz = struct.unpack_from(
            '<IIQQQQ', data, off)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dyn = (p_offset, p_filesz)
    if dyn is None:
        return []
    strtab_addr = None
    pos, size = dyn
    end = pos + size
    while pos < end:
        tag, val = struct.unpack_from('<qQ', data, pos)
        if tag == 0:
            break
        if tag == 5:
            strtab_addr = val
        pos += 16
    if strtab_addr is None:
        return []
    strtab_off = None
    for vaddr, offset, filesz in loads:
        if vaddr <= strtab_addr < vaddr + filesz:
            strtab_off = offset + (strtab_addr - vaddr)
            break
    if strtab_off is None:
        return []
    out = []
    pos, end = dyn
    while pos < end:
        tag, val = struct.unpack_from('<qQ', data, pos)
        if tag == 0:
            break
        if tag == 1:  # DT_NEEDED
            e = data.find(b'\x00', strtab_off + val)
            out.append(data[strtab_off + val:e].decode('utf-8', 'replace'))
        pos += 16
    return out


def main():
    if not SERIAL:
        sys.exit('没有设置 ADB_SERIAL 环境变量（设备序列号）')
    os.makedirs(OUT, exist_ok=True)
    have = {f for f in os.listdir(OUT) if f.endswith('.so') or f == 'adb'}
    pending = ['adb']
    tried = set()
    while pending:
        name = pending.pop()
        if name in tried:
            continue
        tried.add(name)
        if name == 'adb':
            local = os.path.join(OUT, 'adb')
        else:
            if name in have:
                continue
            local = os.path.join(OUT, name)
            size = pull(f'{TERMUX_LIB}/{name}', local)
            if size == 0:
                print(f'  ✗ 取不到 {name}（可能是系统库）')
                continue
            print(f'  ✓ {name}  {size/1024:.0f} KB')
        # adb 的 ELF 结构让程序头解析失效，改用字符串扫描（够用：只去 Termux 里找存在的库）
        raw = open(local, 'rb').read()
        deps = sorted(set(x.decode() for x in re.findall(rb'lib[a-zA-Z0-9_+\-\.]+\.so(?:\.\d+)*', raw)))
        for d in deps:
            if d in SYSTEM_LIBS or d in have:
                continue
            pending.append(d)
    print('\n  结果：')
    total = 0
    for f in sorted(os.listdir(OUT)):
        p = os.path.join(OUT, f)
        if os.path.isfile(p):
            total += os.path.getsize(p)
    print(f'  {len(os.listdir(OUT))} 个文件，合计 {total/1048576:.1f} MB')
    print(f'  目录：{OUT}')


if __name__ == '__main__':
    main()
