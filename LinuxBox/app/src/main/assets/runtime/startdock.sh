#!/bin/sh
# 在容器内启动自研 Dock + macOS 风格顶部菜单栏（先停掉 xfce4-panel 和旧进程）
# 注意：这里绝不能用 pkill -f 匹配 dock.py 的命令行——本脚本自身的 sh -c 参数里
# 也含有该字符串，会把当前 proot 会话一起杀掉（实测）。
export DISPLAY=:1
export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
cdir=/root/.config/linuxbox
PIDF=$cdir/dock.pid
MBF=$cdir/menubar.pid
pkill -x xfce4-panel 2>/dev/null
for f in "$PIDF" "$MBF"; do
  if [ -f "$f" ]; then
    kill "$(cat "$f")" 2>/dev/null
    rm -f "$f"
  fi
done
# 1.15.0：上一版没有记录 pid 的顶栏进程也要清掉
pkill -f 'linuxbox/menubar.py' 2>/dev/null
sleep 1
mkdir -p $cdir/icons
: > $cdir/dock.log
: > $cdir/menubar.log
nohup python3 $cdir/dock.py >/dev/null 2>&1 </dev/null &
echo $! > "$PIDF"
# 顶栏：DPI 与分辨率从文件读（start-desktop.sh 会写好），避免顶部空间算错
LB_DPI=$(cat $cdir/dpi 2>/dev/null)
LB_GEOM=$(cat $cdir/geom 2>/dev/null)
LB_SYSTEM=$(cat $cdir/system 2>/dev/null)
LB_GS=$(cat $cdir/gdk-scale 2>/dev/null)
[ -n "$LB_GS" ] && export GDK_DPI_SCALE="$LB_GS"
export LB_DPI LB_GEOM LB_SYSTEM
nohup python3 $cdir/menubar.py >/dev/null 2>&1 </dev/null &
echo $! > "$MBF"
sleep 4
tail -6 $cdir/menubar.log 2>/dev/null
tail -12 $cdir/dock.log
