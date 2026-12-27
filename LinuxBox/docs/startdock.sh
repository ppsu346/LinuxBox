#!/bin/sh
# 在容器内启动自研 Dock（先停掉 xfce4-panel 和旧的 dock 进程）
# 注意：这里绝不能用 pkill -f 匹配 dock.py 的命令行——本脚本自身的 sh -c 参数里
# 也含有该字符串，会把当前 proot 会话一起杀掉（实测）。
export DISPLAY=:1
export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
PIDF=/root/.config/linuxbox/dock.pid
pkill -x xfce4-panel 2>/dev/null
if [ -f "$PIDF" ]; then
  kill "$(cat "$PIDF")" 2>/dev/null
  rm -f "$PIDF"
fi
sleep 1
mkdir -p /root/.config/linuxbox/icons
: > /root/.config/linuxbox/dock.log
nohup python3 /root/.config/linuxbox/dock.py >/dev/null 2>&1 </dev/null &
echo $! > "$PIDF"
sleep 4
tail -12 /root/.config/linuxbox/dock.log
