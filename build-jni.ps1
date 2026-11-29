# Build libca_node.so (arm64-v8a) - ASCII only, safe for PowerShell 5.1
$ErrorActionPreference = 'Stop'
$ROOT   = 'C:\Users\abstudio\Documents\ContinuousAgent_android'
$NDK    = Join-Path $ROOT 'toolchain\ndk\android-ndk-r26d'
$CLANGXX= Join-Path $NDK  'toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android21-clang++.cmd'
$NC     = Join-Path $NDK  'toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android'
$LIBINC = Join-Path $ROOT 'vendor\rn\package\android\libnode\include\node'
$SRC    = Join-Path $ROOT 'app\jni\bridge.cpp'
$OUTDIR = Join-Path $ROOT 'app\jniLibs\arm64-v8a'

if (-not (Test-Path $CLANGXX)) { throw "clang++ not found: $CLANGXX" }
if (-not (Test-Path $SRC))     { throw "bridge.cpp not found: $SRC" }
New-Item -ItemType Directory -Force -Path $OUTDIR | Out-Null

$out = Join-Path $OUTDIR 'libca_node.so'
$LIBDIR = Join-Path $ROOT 'vendor\rn\package\android\libnode\bin\arm64-v8a'
$args = @(
  '-shared', '-fPIC', '-O2', '-fno-exceptions', '-fno-rtti',
  '-Wall', '-Wno-unused-parameter',
  '-o', $out,
  $SRC,
  '-L', $LIBDIR, '-lnode',
  '-llog', '-static-libstdc++'
)
Write-Output ("CLANGXX=" + $CLANGXX)
Write-Output ("ARGS=" + ($args -join ' '))
& $CLANGXX @args
Write-Output ("RC=" + $LASTEXITCODE)
if (-not (Test-Path $out)) { throw "build failed, no output" }
$f = Get-Item $out
Write-Output ("OK libca_node.so size=" + $f.Length)

# 把 libc++_shared.so 一起准备好（libnode.so 依赖它）
$cxx = Join-Path $NC 'libc++_shared.so'
if (Test-Path $cxx) {
  Copy-Item $cxx (Join-Path $OUTDIR 'libc++_shared.so') -Force
  Write-Output ("libc++_shared.so copied size=" + (Get-Item $cxx).Length)
} else {
  Write-Output ("WARN libc++_shared.so not found at " + $cxx)
  Get-ChildItem -Path (Join-Path $NDK 'toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib') -Recurse -Filter 'libc++_shared.so' | ForEach-Object { "FOUND " + $_.FullName }
}

# 拷贝 libnode.so
$libnode = Join-Path $ROOT 'vendor\rn\package\android\libnode\bin\arm64-v8a\libnode.so'
if (Test-Path $libnode) {
  Copy-Item $libnode (Join-Path $OUTDIR 'libnode.so') -Force
  Write-Output ("libnode.so copied size=" + (Get-Item $libnode).Length)
} else {
  throw "libnode.so not found: $libnode"
}
Write-Output "=== jniLibs/arm64-v8a ==="
Get-ChildItem $OUTDIR | ForEach-Object { "  " + $_.Name + "  " + $_.Length }
