# 一键Linux APK 构建脚本（aapt2 + javac + d8 + apksigner，无需 Gradle）
param(
    # 默认取脚本自身所在目录，工程整体搬到哪里都能直接构建
    [string]$ProjectRoot = $PSScriptRoot,
    [string]$SdkRoot = "D:\android-build",
    [switch]$Offline,
    # 1.34.0：版本号参数化，便于在不动 Config.APP_VERSION（界面显示）的前提下打测试包
    [string]$Version = "1.34.0",
    [int]$VersionCode = 64,
    # 1.35.0-r1（BUILD-002）：正式发布包必须 -Release，清单 debuggable=false
    [switch]$Release
)

# 1.34.0：改为 Continue + 显式检查 $LASTEXITCODE —— javac 的 deprecation 提示走 stderr，
# 在 Stop + 重定向的会话里会被当成终止错误，导致构建在 [3/7] 被误中断
$ErrorActionPreference = "Continue"

# aapt2（android-14 build-tools）打不开带中文的目录路径，会把 res 目录报成
# "failed to open directory: 系统找不到指定的文件"。工程放在中文目录下时，
# 先建一个纯 ASCII 的目录联接（junction）指过来，工具链一律走这个联接路径。
if ($ProjectRoot -match '[^\x00-\x7F]') {
    $asciiLink = Join-Path $env:TEMP ("linuxos-build-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
    if (Test-Path -LiteralPath $asciiLink) { Remove-Item -LiteralPath $asciiLink -Recurse -Force }
    cmd /c mklink /J "$asciiLink" "$ProjectRoot" | Out-Null
    if (-not (Test-Path -LiteralPath $asciiLink)) { throw "无法为中文路径建目录联接：$ProjectRoot" }
    Write-Host "路径含中文，已用目录联接构建：$asciiLink -> $ProjectRoot" -ForegroundColor Yellow
    $ProjectRoot = $asciiLink
}

$env:JAVA_HOME = Join-Path $SdkRoot "jdk\jdk-17.0.21.1+2"
$BT = Join-Path $SdkRoot "bt\android-14"
$ANDROID_JAR = Join-Path $SdkRoot "plat\android-34-ext12\android.jar"
$env:PATH = "$env:JAVA_HOME\bin;$BT;$env:PATH"

$SRC = Join-Path $ProjectRoot "app\src\main"
$OUT = Join-Path $ProjectRoot "build"
$DIST = Join-Path $ProjectRoot "dist"
$VERSION = $Version
$VERSION_CODE = $VersionCode

foreach ($d in @($OUT, $DIST)) {
    if (-not (Test-Path $d)) { New-Item -ItemType Directory -Path $d -Force | Out-Null }
}

# 离线版：把 rootfs 压缩包塞进 assets，构建完再删掉，避免污染在线版
$bundled = Join-Path $SRC "assets\runtime\ubuntu-base.tar.gz"
if (Test-Path $bundled) { Remove-Item -Force $bundled }
if ($Offline) {
    $srcTar = Join-Path $OUT "test\ubuntu-base-26.04.1.tar.gz"
    if (-not (Test-Path $srcTar)) { throw "离线构建需要系统镜像：$srcTar" }
    Copy-Item $srcTar $bundled -Force
    Write-Host "离线模式：已内置系统镜像 $([math]::Round((Get-Item $bundled).Length/1MB,1)) MB" -ForegroundColor Yellow
}

Write-Host "[1/7] 编译资源 (aapt2 compile)" -ForegroundColor Cyan
Remove-Item -Recurse -Force (Join-Path $OUT "compiled.zip"), (Join-Path $OUT "gen"), (Join-Path $OUT "classes"), (Join-Path $OUT "dex") -ErrorAction SilentlyContinue
& "$BT\aapt2.exe" compile --dir (Join-Path $SRC "res") -o (Join-Path $OUT "compiled.zip")
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }

Write-Host "[2/7] 链接资源与清单 (aapt2 link)" -ForegroundColor Cyan
$baseApk = Join-Path $OUT "base.apk"
Remove-Item -Force $baseApk -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path (Join-Path $OUT "gen") -Force | Out-Null
$manifestSrc = Join-Path $SRC "AndroidManifest.xml"
# 1.34.0：清单里写死的 versionCode / versionName 由构建参数覆盖（写一份临时清单给 aapt2）
$manifestOut = Join-Path $OUT "AndroidManifest.build.xml"
$mf = [System.IO.File]::ReadAllText($manifestSrc, [System.Text.Encoding]::UTF8)
$mf = [regex]::Replace($mf, 'android:versionCode="[^"]*"', 'android:versionCode="' + $VERSION_CODE + '"')
$mf = [regex]::Replace($mf, 'android:versionName="[^"]*"', 'android:versionName="' + $VERSION + '"')
if ($Release) {
    # 1.35.0-r1（BUILD-002）：Release 强制关闭调试能力，源码清单保留 true 仅供本地 Debug 构建
    $mf = [regex]::Replace($mf, 'android:debuggable="[^"]*"', 'android:debuggable="false"')
    Write-Host "Release 构建：debuggable=false" -ForegroundColor Yellow
} else {
    Write-Host "Debug 构建：debuggable=true（不可作为正式发布包）" -ForegroundColor Yellow
}
[System.IO.File]::WriteAllText($manifestOut, $mf, (New-Object System.Text.UTF8Encoding($false)))
& "$BT\aapt2.exe" link `
    -o $baseApk `
    -I $ANDROID_JAR `
    --manifest $manifestOut `
    --java (Join-Path $OUT "gen") `
    --min-sdk-version 26 `
    --target-sdk-version 28 `
    --version-code $VERSION_CODE `
    --version-name $VERSION `
    (Join-Path $OUT "compiled.zip")
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

Write-Host "[3/7] 编译 Java 源码 (javac)" -ForegroundColor Cyan
New-Item -ItemType Directory -Path (Join-Path $OUT "classes") -Force | Out-Null
$javaFiles = @()
$javaFiles += Get-ChildItem -Recurse -Filter *.java (Join-Path $SRC "java") | ForEach-Object { $_.FullName }
$javaFiles += Get-ChildItem -Recurse -Filter *.java (Join-Path $OUT "gen") -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }
& "$env:JAVA_HOME\bin\javac.exe" -source 8 -target 8 -encoding UTF-8 -nowarn `
    -bootclasspath $ANDROID_JAR `
    -d (Join-Path $OUT "classes") $javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac 编译失败" }

Write-Host "[4/7] 转换为 dex (d8)" -ForegroundColor Cyan
$classesJar = Join-Path $OUT "classes.jar"
Remove-Item -Force $classesJar -ErrorAction SilentlyContinue
& "$env:JAVA_HOME\bin\jar.exe" cf $classesJar -C (Join-Path $OUT "classes") .
New-Item -ItemType Directory -Path (Join-Path $OUT "dex") -Force | Out-Null
& "$BT\d8.bat" --min-api 26 --lib $ANDROID_JAR --output (Join-Path $OUT "dex") $classesJar
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

Write-Host "[5/7] 打包 dex 与 assets 进 APK" -ForegroundColor Cyan
$unsigned = Join-Path $OUT "unsigned.apk"
Copy-Item $baseApk $unsigned -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unsigned, 'Update')
$existing = $zip.GetEntry("classes.dex")
if ($existing) { $existing.Delete() }
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
    $zip, (Join-Path $OUT "dex\classes.dex"), "classes.dex",
    [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null

# 手工写入 assets（保证条目名使用正斜杠，Android AssetManager 只认 "/"）
$assetsDir = Join-Path $SRC "assets"
if (Test-Path $assetsDir) {
    # 1.35.0-r1（BUILD-001）：本地自检产生的 pyc / __pycache__ 绝不打进 APK
    Get-ChildItem -Recurse -File $assetsDir |
        Where-Object { $_.Extension -ne '.pyc' -and $_.FullName -notmatch '\\__pycache__\\' } |
        ForEach-Object {
        $rel = $_.FullName.Substring($assetsDir.Length).TrimStart('\', '/').Replace('\', '/')
        $entryName = "assets/" + $rel
        $old = $zip.GetEntry($entryName)
        if ($old) { $old.Delete() }
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $_.FullName, $entryName,
            [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
}
$zip.Dispose()

Write-Host "[6/7] 对齐 (zipalign)" -ForegroundColor Cyan
$aligned = Join-Path $OUT "aligned.apk"
Remove-Item -Force $aligned -ErrorAction SilentlyContinue
& "$BT\zipalign.exe" -f -p 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

Write-Host "[7/7] 签名 (apksigner)" -ForegroundColor Cyan
# 1.35.0-r1（BUILD-002）：口令不入库、不写日志，只从环境变量或本地 keystore/keystore.pass 读取
$ksPass = $env:LINUXBOX_KS_PASS
if (-not $ksPass) {
    $passFile = Join-Path $ProjectRoot "keystore\keystore.pass"
    if (Test-Path $passFile) { $ksPass = (Get-Content -LiteralPath $passFile -Raw).Trim() }
}
if (-not $ksPass) {
    throw "缺少签名口令：请设置环境变量 LINUXBOX_KS_PASS，或提供 keystore\keystore.pass（该文件不入库）"
}
$ks = Join-Path $ProjectRoot "keystore\linuxbox.jks"
if (-not (Test-Path $ks)) {
    Write-Host "未找到 keystore\linuxbox.jks：将生成新的签名密钥（新密钥签出的 APK 不能覆盖安装旧版本）" -ForegroundColor Yellow
    New-Item -ItemType Directory -Path (Split-Path $ks) -Force | Out-Null
    & "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -v `
        -keystore $ks -alias linuxbox -keyalg RSA -keysize 2048 -validity 10950 `
        -storepass $ksPass -keypass $ksPass `
        -dname "CN=LinuxBox, OU=Home, O=LinuxBox, L=Guangzhou, ST=Guangdong, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool 失败" }
}

$suffix = if ($Offline) { "-offline" } else { "" }
$final = Join-Path $DIST "掌上Linux-$VERSION$suffix.apk"
Remove-Item -Force $final -ErrorAction SilentlyContinue
& "$BT\apksigner.bat" sign `
    --ks $ks --ks-key-alias linuxbox `
    --ks-pass "pass:$ksPass" --key-pass "pass:$ksPass" `
    --min-sdk-version 26 `
    --out $final $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner 签名失败" }

& "$BT\apksigner.bat" verify --print-certs $final | Out-String | Write-Host

$size = [math]::Round((Get-Item $final).Length / 1MB, 2)
if (Test-Path $bundled) { Remove-Item -Force $bundled }
Write-Host ""
Write-Host "构建完成：$final （$size MB）" -ForegroundColor Green









