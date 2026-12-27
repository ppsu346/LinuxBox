#!/bin/bash
# 掌上Linux · VS Code 启动器（proot 适配）
# 用法：vscode.sh            打开 VS Code
#       vscode.sh <目录>     打开指定目录/工作区
#       vscode.sh <文件>     打开指定文件
export HOME=/root
export USER=root
export LANG=zh_CN.UTF-8
export LANGUAGE=zh_CN:zh
export DISPLAY="${DISPLAY:-:1}"
export XDG_RUNTIME_DIR=/tmp/runtime-root
mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null && chmod 700 "$XDG_RUNTIME_DIR" 2>/dev/null

CODE=/opt/vscode/bin/code
DATA=/root/.config/Code
EXT=/root/.vscode/extensions

# proot 里没有 user namespace：必须 --no-sandbox；没有真实 GPU：--disable-gpu 走软件渲染；
# 平板 1920×1200 @144dpi：强制 1.5 倍缩放，菜单/按钮/代码字号才看得清
exec "$CODE" \
  --no-sandbox \
  --disable-gpu \
  --disable-dev-shm-usage \
  --disable-gpu-compositing \
  --password-store=basic \
  --force-device-scale-factor=1.5 \
  --user-data-dir="$DATA" \
  --extensions-dir="$EXT" \
  --locale=zh-cn \
  --disable-workspace-trust \
  "$@"