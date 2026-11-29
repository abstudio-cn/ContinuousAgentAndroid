#!/usr/bin/env node
/**
 * ContinuousAgent Android 构建脚本（不依赖 Gradle）
 *
 * 链路：aapt2 compile -> aapt2 link -> javac -> d8 -> 塞入 classes.dex -> zipalign -> apksigner
 * 依赖：toolchain/ 下的 JDK、Android build-tools、platform android.jar
 *      （由 setup-toolchain.ps1 准备，脚本会自动探测实际目录名）
 *
 * 用法：node build.mjs            （完整构建）
 *       node build.mjs --clean    （只清理 build 目录）
 */
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.dirname(fileURLToPath(import.meta.url));
const APP = path.join(ROOT, 'app');
const BUILD_ROOT = path.join(ROOT, 'build');
const RUN_STAMP = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
const BUILD = path.join(BUILD_ROOT, 'run-' + RUN_STAMP);
const OUT = path.join(ROOT, 'out');
const TC = path.join(ROOT, 'toolchain');

const VERSION_NAME = '2.0.1';
const VERSION_CODE = '3';
// 上游 ContinuousAgent 项目（提供 dist/ 与 public/），可用 CA_SRC_PROJECT 覆盖
const SRC_PROJECT = process.env.CA_SRC_PROJECT || 'C:\\Users\\abstudio\\Documents\\ContinuousAgent';
const JNI_ABI = 'arm64-v8a';
const MIN_SDK = '21';
const TARGET_SDK = '34';
const KEYSTORE = path.join(OUT, 'ca-release.keystore');
const KS_PASS = 'cafix123';
const KS_ALIAS = 'ca';

const log = (m) => console.log('[build] ' + m);
const fail = (m) => { console.error('[build][ERROR] ' + m); process.exit(1); };

/** 递归查找所有同名文件 */
function findAll(rootDir, fileName) {
  const out = [];
  if (!fs.existsSync(rootDir)) return out;
  const stack = [rootDir];
  while (stack.length) {
    const cur = stack.pop();
    let ents;
    try { ents = fs.readdirSync(cur, { withFileTypes: true }); } catch { continue; }
    for (const e of ents) {
      const p = path.join(cur, e.name);
      if (e.isDirectory()) stack.push(p);
      else if (e.name.toLowerCase() === fileName.toLowerCase()) out.push(p);
    }
  }
  return out;
}

const findFirst = (dir, name) => findAll(dir, name)[0] || null;

/** 找 JDK 工具：只认上级目录存在 lib/jvm.cfg 的完整 JDK（跳过解压残缺的副本） */
function findJdkTool(name) {
  const all = findAll(TC, name);
  return all.find((p) => fs.existsSync(path.join(path.dirname(p), '..', 'lib', 'jvm.cfg'))) || all[0] || null;
}

function walk(dir, filter, acc = []) {
  if (!fs.existsSync(dir)) return acc;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p, filter, acc);
    else if (!filter || filter(p)) acc.push(p);
  }
  return acc;
}

function run(cmd, args, opts = {}) {
  const shown = path.basename(cmd).replace(/\.exe$/i, '') + ' ' +
    args.map((a) => (a.length > 70 ? a.slice(0, 67) + '...' : a)).join(' ');
  log(shown);
  try {
    execFileSync(cmd, args, { stdio: 'inherit', ...opts });
  } catch (e) {
    fail('命令失败：' + shown + '\n' + (e && e.message ? e.message : e));
  }
}

const runBat = (batPath, args, opts) => run('cmd.exe', ['/c', batPath, ...args], opts);

// ---------- 1. 定位工具链 ----------
if (!fs.existsSync(TC)) fail('缺少 toolchain 目录：' + TC + '\n请先运行 setup-toolchain.ps1 准备 JDK 与 Android SDK');

const javac = findJdkTool('javac.exe');
const keytool = findJdkTool('keytool.exe');
const aapt2 = findFirst(TC, 'aapt2.exe');
const d8 = findFirst(TC, 'd8.bat');
const zipalign = findFirst(TC, 'zipalign.exe');
const apksigner = findFirst(TC, 'apksigner.bat');
const androidJar = findFirst(TC, 'android.jar');

const missing = Object.entries({ javac, keytool, aapt2, d8, zipalign, apksigner, androidJar })
  .filter(([, v]) => !v).map(([k]) => k);
if (missing.length) fail('工具链不完整，缺少：' + missing.join(', ') + '\n请重新运行 setup-toolchain.ps1');

const jdkBin = path.dirname(javac);
const env = { ...process.env, JAVA_HOME: path.dirname(jdkBin), PATH: jdkBin + ';' + process.env.PATH };

log('javac     = ' + javac);
log('aapt2     = ' + aapt2);
log('d8        = ' + d8);
log('apksigner = ' + apksigner);
log('android.jar = ' + androidJar);

// ---------- 2. 准备构建目录 ----------
// 本机关闭了删除能力，脚本全程不删除任何文件：每次构建落在 build/run-<时间戳>/，旧产物自行保留。
log('构建目录 = ' + BUILD);
for (const d of ['gen', 'classes', 'dex', 'res']) fs.mkdirSync(path.join(BUILD, d), { recursive: true });
fs.mkdirSync(OUT, { recursive: true });

// ---------- 3. aapt2 compile ----------
const resZip = path.join(BUILD, 'res', 'compiled.zip');
run(aapt2, ['compile', '--dir', path.join(APP, 'res'), '-o', resZip], { env });

// ---------- 3.5 内嵌 Node 程序：把上游 dist + public 同步进来并打成 assets/nodeapp.zip ----------
const NODEAPP_SRC = path.join(APP, 'nodeapp');
const ASSETS_DIR = path.join(APP, 'assets');
const NODEAPP_ZIP = path.join(ASSETS_DIR, 'nodeapp.zip');

function copyTree(from, to) {
  fs.mkdirSync(to, { recursive: true });
  for (const e of fs.readdirSync(from, { withFileTypes: true })) {
    const src = path.join(from, e.name);
    const dst = path.join(to, e.name);
    if (e.isDirectory()) copyTree(src, dst);
    else fs.copyFileSync(src, dst);
  }
}

const distSrc = path.join(SRC_PROJECT, 'dist');
const publicSrc = path.join(SRC_PROJECT, 'public');
if (!fs.existsSync(path.join(distSrc, 'server', 'index.js'))) {
  fail('缺少 ' + path.join(distSrc, 'server', 'index.js') + '\n请先在 ' + SRC_PROJECT + ' 执行 npm run build');
}
if (!fs.existsSync(publicSrc)) fail('缺少静态目录 ' + publicSrc);
if (!fs.existsSync(NODEAPP_SRC)) fail('缺少内嵌程序源目录 ' + NODEAPP_SRC);

log('同步服务端产物 <- ' + SRC_PROJECT);
const dstServer = path.join(NODEAPP_SRC, 'dist', 'server');
const dstClient = path.join(NODEAPP_SRC, 'dist', 'public');
const dstShared = path.join(NODEAPP_SRC, 'dist', 'shared');
const dstStatic = path.join(NODEAPP_SRC, 'public');
// 服务端产物里 import '../shared/*.js'，所以 dist/shared 是服务端的必需依赖，不能只拷 server
if (!fs.existsSync(path.join(distSrc, 'shared'))) {
  fail('缺少 ' + path.join(distSrc, 'shared') + '（服务端产物依赖 dist/shared）');
}
for (const d of [dstServer, dstClient, dstShared, dstStatic]) fs.mkdirSync(d, { recursive: true });
copyTree(path.join(distSrc, 'server'), dstServer);
copyTree(path.join(distSrc, 'public'), dstClient);
copyTree(path.join(distSrc, 'shared'), dstShared);
copyTree(publicSrc, dstStatic);

// ---------- 3.5.1 无 ICU 运行时的兼容改写 ----------
// libnode（预编译）是 --with-intl=none 构建，不支持 \p{...} 这类 Unicode 属性转义，
// 模块一加载就抛 SyntaxError: Invalid property name in character class。
// 这里把唯一一处改写成等价字符类（保留字母/数字，其余含标点符号空白全删）。
const ICU_PATCHES = [
  {
    file: path.join(dstServer, 'tips.js'),
    from: '/[\\s\\p{P}\\p{S}]+/gu',
    to: '/[^0-9a-z\\u00c0-\\u024f\\u0370-\\u04ff\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uac00-\\ud7af]+/gu',
    why: '提示词去重比较：去掉标点/符号/空白',
  },
];
for (const patch of ICU_PATCHES) {
  if (!fs.existsSync(patch.file)) fail('ICU 兼容改写目标不存在：' + patch.file);
  const srcText = fs.readFileSync(patch.file, 'utf8');
  const hits = srcText.split(patch.from).length - 1;
  if (hits !== 1) {
    fail('ICU 兼容改写锚点命中 ' + hits + ' 次（期望 1）：' + path.basename(patch.file) + ' ← ' + patch.from + '\n上游可能改了这一行，请更新 build.mjs 的 ICU_PATCHES');
  }
  fs.writeFileSync(patch.file, srcText.split(patch.from).join(patch.to), 'utf8');
  log('ICU 兼容改写 ' + path.basename(patch.file) + '（' + patch.why + '）');
}
log('nodeapp 文件数 = ' + walk(NODEAPP_SRC).length);

// assets 里只放单个 zip：aapt2 会按扩展名忽略某些资源，目录形态不可靠，zip 最稳
fs.mkdirSync(ASSETS_DIR, { recursive: true });
const zipInBuild = path.join(BUILD, 'nodeapp.zip');
run('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-Command', [
  'Add-Type -AssemblyName System.IO.Compression.FileSystem',
  '[System.IO.Compression.ZipFile]::CreateFromDirectory($env:CA_SRC,$env:CA_ZIP,[System.IO.Compression.CompressionLevel]::Optimal,$false)',
  'Write-Output "zip-ok"',
].join('; ')], { env: { ...env, CA_SRC: NODEAPP_SRC, CA_ZIP: zipInBuild } });
fs.copyFileSync(zipInBuild, NODEAPP_ZIP);
log('nodeapp.zip = ' + fs.statSync(NODEAPP_ZIP).size + ' bytes');

// ---------- 3.6 原生库（libnode / libc++_shared / libca_node）----------
const JNI_DIR = path.join(APP, 'jniLibs', JNI_ABI);
const nativeLibs = fs.existsSync(JNI_DIR)
  ? fs.readdirSync(JNI_DIR).filter((f) => f.endsWith('.so')).map((f) => ({ name: f, path: path.join(JNI_DIR, f) }))
  : [];
if (!nativeLibs.length) fail('缺少原生库：' + JNI_DIR + '\n请先运行 build-jni.ps1');
for (const lib of nativeLibs) {
  if (!fs.existsSync(lib.path)) fail('原生库不存在：' + lib.path);
  log('native: ' + lib.name + ' ' + fs.statSync(lib.path).size + ' bytes');
}

// ---------- 4. aapt2 link ----------
const baseApk = path.join(BUILD, 'base.apk');
run(aapt2, [
  'link',
  '-o', baseApk,
  '-I', androidJar,
  '--manifest', path.join(APP, 'AndroidManifest.xml'),
  '--java', path.join(BUILD, 'gen'),
  '-A', ASSETS_DIR,
  '--min-sdk-version', MIN_SDK,
  '--target-sdk-version', TARGET_SDK,
  '--version-code', VERSION_CODE,
  '--version-name', VERSION_NAME,
  resZip,
], { env });

// ---------- 5. javac ----------
const javaFiles = walk(path.join(BUILD, 'gen'), (p) => p.endsWith('.java'))
  .concat(walk(path.join(APP, 'java'), (p) => p.endsWith('.java')));
if (!javaFiles.length) fail('没有找到任何 .java 源文件');
log('编译 Java 源文件 ' + javaFiles.length + ' 个');
run(javac, [
  '-encoding', 'UTF-8',
  '-source', '8', '-target', '8',
  '-bootclasspath', androidJar,
  '-d', path.join(BUILD, 'classes'),
  ...javaFiles,
], { env });

// ---------- 6. d8 ----------
const classFiles = walk(path.join(BUILD, 'classes'), (p) => p.endsWith('.class'));
log('dex 化 class 文件 ' + classFiles.length + ' 个');
// d8.bat is invoked through cmd.exe, whose command line is capped at 8191 chars: a long
// class list dies with "too many parameters" / "syntax incorrect". Pass args via a file.
const d8Args = [
  '--release',
  '--lib', androidJar,
  '--min-api', MIN_SDK,
  '--output', path.join(BUILD, 'dex'),
  ...classFiles,
];
const d8ArgFile = path.join(BUILD, 'd8args.txt');
fs.writeFileSync(d8ArgFile, d8Args.join('\n'), 'utf8');
if (d8Args.some((a) => /\s/.test(a))) fail('d8 arg contains whitespace: ' + d8ArgFile);
runBat(d8, ['@' + d8ArgFile], { env });

const dexFile = path.join(BUILD, 'dex', 'classes.dex');
if (!fs.existsSync(dexFile)) fail('d8 未产出 classes.dex');
log('classes.dex = ' + fs.statSync(dexFile).size + ' bytes');

// ---------- 7. 把 classes.dex 与原生库写进 APK ----------
const withDex = path.join(BUILD, 'with-dex.apk');
fs.copyFileSync(baseApk, withDex);
const injectPairs = [{ entry: 'classes.dex', file: dexFile, level: 'Optimal' }];
for (const lib of nativeLibs) {
  injectPairs.push({ entry: 'lib/' + JNI_ABI + '/' + lib.name, file: lib.path, level: 'NoCompression' });
}
const injectScript = [
  'Add-Type -AssemblyName System.IO.Compression.FileSystem',
  '$pairs = ConvertFrom-Json $env:CA_PAIRS',
  '$z = [System.IO.Compression.ZipFile]::Open($env:CA_APK,"Update")',
  'foreach ($p in $pairs) {',
  '  $lvl = [System.IO.Compression.CompressionLevel]::Optimal',
  '  if ($p.level -eq "NoCompression") { $lvl = [System.IO.Compression.CompressionLevel]::NoCompression }',
  '  $old = $z.GetEntry($p.entry)',
  '  if ($old -ne $null) { $old.Delete() }',
  '  $e = $z.CreateEntry($p.entry, $lvl)',
  '  $s = $e.Open()',
  '  $fs = [System.IO.File]::OpenRead($p.file)',
  '  $fs.CopyTo($s)',
  '  $fs.Close(); $s.Close()',
  '  Write-Output ("injected " + $p.entry + " (" + $p.level + ")")',
  '}',
  '$z.Dispose()',
].join('\n');
run('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-Command', injectScript],
  { env: { ...env, CA_APK: withDex, CA_PAIRS: JSON.stringify(injectPairs) } });

// ---------- 8. zipalign ----------
const aligned = path.join(BUILD, 'aligned.apk');
run(zipalign, ['-p', '-f', '4', withDex, aligned], { env });

// ---------- 9. 签名 ----------
if (!fs.existsSync(KEYSTORE)) {
  log('生成签名密钥：' + KEYSTORE);
  run(keytool, [
    '-genkeypair', '-noprompt',
    '-keystore', KEYSTORE,
    '-storetype', 'PKCS12',
    '-alias', KS_ALIAS,
    '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
    '-storepass', KS_PASS, '-keypass', KS_PASS,
    '-dname', 'CN=ContinuousAgent,OU=Mobile,O=ContinuousAgent,L=Shanghai,ST=Shanghai,C=CN',
  ], { env });
}

const finalApk = path.join(OUT, 'ContinuousAgent-' + VERSION_NAME + '.apk');
runBat(apksigner, [
  'sign',
  '--ks', KEYSTORE,
  '--ks-key-alias', KS_ALIAS,
  '--ks-pass', 'pass:' + KS_PASS,
  '--key-pass', 'pass:' + KS_PASS,
  '--min-sdk-version', MIN_SDK,
  '--out', finalApk,
  aligned,
], { env });

runBat(apksigner, ['verify', '--min-sdk-version', MIN_SDK, '--print-certs', finalApk], { env });

const size = fs.statSync(finalApk).size;
log('=== 完成 ===');
log('APK: ' + finalApk);
log('大小: ' + (size / 1024 / 1024).toFixed(2) + ' MB');
