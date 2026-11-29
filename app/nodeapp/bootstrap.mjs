/**
 * APK 内嵌 Node 的启动脚本。
 *
 * 为什么需要它：d8/Android 侧只认「入口脚本」，而且我们要在 import 服务端之前
 *  ① 把 console / 未捕获异常统一落到 filesDir/data/node.log（Android 上 stdout 是 /dev/null）
 *  ② 保留一个活跃句柄，避免服务端模块装载后事件循环意外变空导致 node::Start 立刻返回
 */
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { pathToFileURL } from 'node:url';

const logDir = process.env.CA_LOG_DIR || path.join(process.cwd(), 'data');
const logFile = path.join(logDir, 'node.log');
const MAX_LOG_BYTES = 2 * 1024 * 1024;

function write(line) {
  try {
    fs.mkdirSync(logDir, { recursive: true });
  } catch {
    /* ignore */
  }
  try {
    if (fs.existsSync(logFile) && fs.statSync(logFile).size > MAX_LOG_BYTES) {
      fs.renameSync(logFile, logFile + '.1');
    }
  } catch {
    /* ignore */
  }
  try {
    fs.appendFileSync(logFile, '[' + new Date().toISOString() + '] ' + line + '\n');
  } catch {
    /* ignore */
  }
}

write('=== bootstrap start ===');
write('node=' + process.version + ' platform=' + process.platform + ' arch=' + process.arch);
write('execPath=' + process.execPath);
write('cwd=' + process.cwd());
write('dataDir=' + process.env.CONTINUOUS_AGENT_DATA_DIR);
write('port=' + process.env.PORT + ' host=' + process.env.HOST);

// 兜底把控制台输出也写进文件
for (const key of ['log', 'info', 'warn', 'error', 'debug']) {
  const original = console[key].bind(console);
  console[key] = (...args) => {
    write('[' + key + '] ' + args.map((a) => (typeof a === 'string' ? a : safeInspect(a))).join(' '));
    original(...args);
  };
}

function safeInspect(v) {
  try {
    if (v instanceof Error) return v.stack || String(v);
    return typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v);
  } catch {
    return String(v);
  }
}

process.on('uncaughtException', (e) => write('UNCAUGHT: ' + safeInspect(e)));
process.on('unhandledRejection', (e) => write('UNHANDLED REJECTION: ' + safeInspect(e)));
process.on('beforeExit', (code) => {
  let handles = 'n/a';
  try {
    if (typeof process._getActiveHandles === 'function') handles = String(process._getActiveHandles().length);
  } catch {
    /* ignore */
  }
  write('beforeExit code=' + code + ' activeHandles=' + handles);
});
process.on('exit', (code) => write('exit code=' + code));

// 活跃心跳：既用于判断进程是否还活着，也保证事件循环不会瞬间变空
let ticks = 0;
const heartbeat = setInterval(() => {
  ticks++;
  if (ticks % 6 === 0) write('alive ' + ticks * 5 + 's');
}, 5000);
write('heartbeat armed');

const entry = path.resolve(process.cwd(), 'dist/server/index.js');
write('importing ' + entry);
try {
  await import(pathToFileURL(entry).href);
  write('import returned (module evaluated)');
} catch (e) {
  write('IMPORT FAILED: ' + safeInspect(e));
  // 引擎没起来就不要靠心跳吊着，否则 Java 侧/人都会误以为进程「活着」
  clearInterval(heartbeat);
  write('engine did not start, exiting');
  setTimeout(() => process.exit(1), 100);
}
write('after import: pending heartbeat ticks=' + ticks);

// 保持引用，避免被当成不可达
if (heartbeat === null) {
  write('heartbeat missing');
}
