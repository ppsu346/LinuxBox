#!/bin/bash
# 掌上Linux · VS Code（arm64）联网安装器
# 用法：在「软件商城」里点 VS Code 的「安装」，或在终端里执行 bash /root/install-vscode.sh
# 流程：补运行依赖 → 从微软官方下载 linux-arm64 包（约 340 MB）→ 解到 /opt/vscode
#       → 写启动器 /root/vscode.sh 与设置 → 在线安装 Python / Pylance / 中文语言包扩展
set -u
export HOME=/root
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ARCH="$(uname -m)"
if [ "$ARCH" != "aarch64" ]; then
  echo "✗ 这个安装包是给 arm64 平板用的，当前架构是 $ARCH"
  exit 1
fi

echo ">>> [1/5] 检查运行依赖"
if command -v pacman >/dev/null 2>&1; then
  pacman -S --noconfirm --needed gtk3 nss alsa-lib libxss libnotify libsecret curl >/dev/null 2>&1 || true
elif command -v apt-get >/dev/null 2>&1; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq >/dev/null 2>&1 || true
  apt-get install -y --no-install-recommends libgtk-3-0t64 libnss3 libasound2t64 libxss1 libnotify4 \
      libsecret-1-0 libgbm1 curl ca-certificates >/dev/null 2>&1 || \
  apt-get install -y --no-install-recommends libgtk-3-0 libnss3 libasound2 libxss1 libnotify4 \
      libsecret-1-0 libgbm1 curl ca-certificates >/dev/null 2>&1 || true
fi

echo ">>> [2/5] 从微软官方下载 VS Code（linux-arm64，约 340 MB，请耐心等）"
URL="https://update.code.visualstudio.com/latest/linux-arm64/stable"
TAR=/tmp/code-arm64.tar.gz
rm -f "$TAR"
ok=""
for i in 1 2 3; do
  if curl -fL --retry 2 --connect-timeout 20 --max-time 1500 -o "$TAR" "$URL"; then ok=1; break; fi
  echo "  第 $i 次下载失败，3 秒后重试…"
  sleep 3
done
SIZE=$(stat -c%s "$TAR" 2>/dev/null || echo 0)
echo "  下载大小：$SIZE 字节"
if [ -z "$ok" ] || [ "$SIZE" -lt 100000000 ]; then
  echo "✗ 下载失败，请检查网络后重试"
  rm -f "$TAR"
  exit 1
fi

echo ">>> [3/5] 解压到 /opt/vscode（约 900 MB，需要 1~2 分钟）"
rm -rf /opt/VSCode-linux-arm64 /opt/vscode
mkdir -p /opt
if command -v bsdtar >/dev/null 2>&1; then
  bsdtar -xzf "$TAR" -C /opt || { echo "✗ 解压失败"; exit 1; }
else
  tar -xzf "$TAR" -C /opt || { echo "✗ 解压失败"; exit 1; }
fi
rm -rf /opt/vscode
mv /opt/VSCode-linux-arm64 /opt/vscode || { echo "✗ 解压目录不对"; exit 1; }
rm -f "$TAR"
chmod +x /opt/vscode/bin/code /opt/vscode/code 2>/dev/null || true
echo "  VS Code 版本：$(/opt/vscode/bin/code --version --no-sandbox 2>/dev/null | head -1)"

echo ">>> [4/5] 写启动器与平板化设置"
if [ ! -f /root/vscode.sh ]; then
  cat > /root/vscode.sh <<'VSEOF'
#!/bin/bash
# 掌上Linux · VS Code 启动器（proot 适配）
export HOME=/root
export USER=root
export LANG=zh_CN.UTF-8
export LANGUAGE=zh_CN:zh
export DISPLAY="${DISPLAY:-:1}"
export XDG_RUNTIME_DIR=/tmp/runtime-root
mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null && chmod 700 "$XDG_RUNTIME_DIR" 2>/dev/null
exec /opt/vscode/bin/code \
  --no-sandbox \
  --disable-gpu \
  --disable-dev-shm-usage \
  --password-store=basic \
  --force-device-scale-factor=1.5 \
  --user-data-dir=/root/.config/Code \
  --extensions-dir=/root/.vscode/extensions \
  "$@"
VSEOF
fi
chmod +x /root/vscode.sh
mkdir -p /root/.config/Code/User /root/.vscode/extensions /usr/local/bin
ln -sf /root/vscode.sh /usr/local/bin/code 2>/dev/null || true
if [ ! -f /root/.config/Code/User/settings.json ] && [ -f /root/.config/linuxbox/vscode-settings.json ]; then
  cp -f /root/.config/linuxbox/vscode-settings.json /root/.config/Code/User/settings.json
fi
if [ ! -f /root/.config/Code/argv.json ]; then
  printf '{ "locale": "zh-cn" }\n' > /root/.config/Code/argv.json
fi

echo ">>> [5/5] 安装扩展：Python / Pylance / debugpy / 中文语言包（联网，约 100 MB）"
if ! ls /root/.vscode/extensions 2>/dev/null | grep -q '^ms-python.python'; then
  # 注意：Electron 的 --install-extension 装完不会自己退出，要限时并检查目录是否落地
  for ext in ms-python.python ms-python.debugpy ms-python.vscode-pylance MS-CEINTL.vscode-language-pack-zh-hans; do
    echo "  → $ext"
    timeout 240 /opt/vscode/bin/code --install-extension "$ext" --force --no-sandbox \
        --user-data-dir=/root/.config/Code --extensions-dir=/root/.vscode/extensions \
        >/dev/null 2>&1 || true
    pkill -9 -x code 2>/dev/null || true
    key="$(echo "$ext" | tr 'A-Z' 'a-z')"
    if ls /root/.vscode/extensions 2>/dev/null | grep -qi "^${key}-"; then
      echo "  ✓ $ext"
    else
      echo "  ! $ext 没装上（可以稍后在 VS Code 扩展面板里手动装）"
    fi
    sleep 1
  done
fi

if [ -x /root/linuxbox-refresh-desktop.sh ]; then
  bash /root/linuxbox-refresh-desktop.sh >/dev/null 2>&1 || true
fi
echo "VSCODE_OK"