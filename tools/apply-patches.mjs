#!/usr/bin/env node
/**
 * DSH 安卓补丁：把两处平台假设改掉，让它在 Android 上能启动。
 *
 * 详细背景见 docs/how-it-works.md 第 3、4 节。
 *
 * 用法：
 *   node apply-patches.mjs                      自动找 dsh 安装位置
 *   node apply-patches.mjs --root <path>        指定 dsh 包根目录
 *   node apply-patches.mjs --verify             只检查，不改文件
 *   node apply-patches.mjs --revert             从 .orig 还原
 */

import { createRequire } from 'node:module';
import { existsSync, readFileSync, writeFileSync, copyFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import path from 'node:path';

createRequire(import.meta.url);

const args = process.argv.slice(2);
const flag = (n) => args.includes(n);
const value = (n) => {
  const i = args.indexOf(n);
  return i >= 0 ? args[i + 1] : undefined;
};

const VERIFY = flag('--verify');
const REVERT = flag('--revert');

function findDshRoot() {
  const explicit = value('--root');
  if (explicit) return explicit;

  try {
    const which = execFileSync('sh', ['-c', 'command -v dsh'], { encoding: 'utf8' }).trim();
    if (which) {
      let resolved = which;
      try {
        resolved = execFileSync('sh', ['-c', `readlink -f "${which}"`], { encoding: 'utf8' }).trim() || which;
      } catch { /* 不是软链 */ }
      const m = resolved.match(/^(.*\/node_modules\/@deepseek-ai\/dsh)\//);
      if (m && existsSync(path.join(m[1], 'package.json'))) return m[1];
    }
  } catch { /* 没装 dsh */ }

  try {
    const root = execFileSync('sh', ['-c', 'npm root -g'], { encoding: 'utf8' }).trim();
    const cand = path.join(root, '@deepseek-ai', 'dsh');
    if (existsSync(cand)) return cand;
  } catch { /* 忽略 */ }

  return undefined;
}

const BOOT_REL = 'node_modules/@deepseek-ai/dsh-app-boot/lib/index.js';

const BOOT_ORIGINAL = `function internalModules() {
	const addon = createRequire(import.meta.url)("node-addon-require-builtin");
	const esmModule = addon.requireBuiltin("internal/modules/esm/loader");
	const cjsModule = addon.requireBuiltin("internal/modules/cjs/loader");
	const cjsHelpers = addon.requireBuiltin("internal/modules/helpers");
	const esmUtils = addon.requireBuiltin("internal/modules/esm/utils");
	const esmResolve = addon.requireBuiltin("internal/modules/esm/resolve");`;

const BOOT_PATCHED = `function internalModules() {
	// [android-patch] 安卓没有 require_builtin 原生模块；
	// 用 node --expose-internals 自带的 require 拿同样的内部模块。
	const _req = createRequire(import.meta.url);
	const esmModule = _req("internal/modules/esm/loader");
	const cjsModule = _req("internal/modules/cjs/loader");
	const cjsHelpers = _req("internal/modules/helpers");
	const esmUtils = _req("internal/modules/esm/utils");
	const esmResolve = _req("internal/modules/esm/resolve");`;

const BOOT_MARKS = ['[android-patch]'];

const FLOCK_REL = 'node_modules/@deepseek-ai/node-addon-system/lib/flock.js';
const FLOCK_MARKS = ['android-patch'];

const FLOCK_STUB = `/** [android-patch] Android 上 process.platform 是 "android"，
 *  官方实现只认 linux/darwin 并加载原生模块（安卓没有）。
 *  手机通常只有一个 dsh 进程，文件锁退化为"总是成功"。
 */
export async function tryLockExclusive(_fd) {
  return;
}
`;

let changed = 0;
let skipped = 0;
let failed = 0;

function report(ok, msg) {
  const mark = ok === true ? '  ✓' : ok === false ? '  ✗' : '  ·';
  console.log(`${mark} ${msg}`);
}

function patchFile(root, rel, { markers, apply, patchedWhen }) {
  const file = path.join(root, rel);
  const backup = `${file}.orig`;

  if (!existsSync(file) && !existsSync(backup)) {
    report(false, `${rel} 不存在（版本不匹配）`);
    failed++;
    return;
  }

  if (REVERT) {
    if (existsSync(backup)) {
      copyFileSync(backup, file);
      report(true, `${rel} 已还原`);
      changed++;
    } else {
      report(null, `${rel} 没有备份`);
      skipped++;
    }
    return;
  }

  const src = existsSync(file) ? readFileSync(file, 'utf8') : '';
  if (markers.some((m) => src.includes(m)) || (patchedWhen?.(src) ?? false)) {
    report(null, `${rel} 已打过补丁`);
    skipped++;
    return;
  }

  const next = apply(src);
  if (next === undefined) {
    report(false, `${rel} 找不到锚点（dsh 版本变了？）`);
    failed++;
    return;
  }

  if (VERIFY) {
    report(true, `${rel} 可打补丁`);
    return;
  }

  if (!existsSync(backup)) copyFileSync(file, backup);
  writeFileSync(file, next, 'utf8');
  report(true, `${rel} 已打补丁`);
  changed++;
}

function main() {
  const root = findDshRoot();
  if (!root) {
    console.error('找不到 dsh。先 npm i -g @deepseek-ai/dsh，或用 --root 指定。');
    process.exit(2);
  }

  console.log(`dsh 位置：${root}`);
  console.log(`dsh 版本：${JSON.parse(readFileSync(path.join(root, 'package.json'), 'utf8')).version}`);
  console.log(`平台：${process.platform}-${process.arch}  Node ${process.version}`);
  console.log('');

  if (process.platform !== 'android' && !flag('--force')) {
    console.log('  当前不是安卓环境（Termux 下应为 android）。确实要试就加 --force。');
    process.exit(1);
  }

  patchFile(root, BOOT_REL, {
    markers: BOOT_MARKS,
    apply: (s) => (s.includes(BOOT_ORIGINAL) ? s.replace(BOOT_ORIGINAL, BOOT_PATCHED) : undefined),
  });

  patchFile(root, FLOCK_REL, {
    markers: FLOCK_MARKS,
    patchedWhen: (s) => !s.includes('ERR_FLOCK_UNSUPPORTED_PLATFORM'),
    apply: (s) => (s.includes('tryLockExclusive') ? FLOCK_STUB : undefined),
  });

  console.log('');
  if (failed > 0) {
    console.log(`完成：${changed} 改，${skipped} 跳过，${failed} 失败。`);
    process.exit(1);
  }
  console.log(`完成：${changed} 改，${skipped} 跳过。`);
}

main();
