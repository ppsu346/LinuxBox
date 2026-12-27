#!/bin/sh
# 测试用：启动 Dock 并开一个 xterm 窗口
export DISPLAY=:1
export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
export LB_DPI=${LB_DPI:-144}
sh /root/startdock.sh >/dev/null 2>&1
sleep 1
if ! pgrep -x xterm >/dev/null 2>&1; then
  nohup xterm -T "终端" -fa "Monospace" -fs 12 -bg "#12141a" -fg "#e8e8ea" \
    >/dev/null 2>&1 </dev/null &
fi
sleep 3
tail -6 /root/.config/linuxbox/dock.log
