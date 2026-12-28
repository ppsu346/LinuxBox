#!/bin/sh
# 在容器内启动自研 Dock + macOS 风格顶部菜单栏（先停掉 xfce4-panel 和旧进程）
# 注意：这里绝不能用 pkill -f 匹配 dock.py 的命令行——本脚本自身的 sh -c 参数里
# 也含有该字符串，会把当前 proot 会话一起杀掉（实测）。
# DS-001~007：dock.py / menubar.py 已改为只依赖 lds Desktop Core，
# 这里负责设置 PYTHONPATH、跑一次模块自检、并在 lds 缺失时保留 XFCE 面板兜底。
export DISPLAY=:1
export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
cdir=/root/.config/linuxbox
PIDF=$cdir/dock.pid
MBF=$cdir/menubar.pid
SUPF=$cdir/supervisor.pid

# DS-007：lds 包由 Installer.ensureDock 铺进来；缺失时不要杀掉 xfce4-panel，
# 否则看门狗会反复拉起一个必然 ImportError 的 Dock（桌面反而没有任务栏）。
if [ ! -f "$cdir/lds/core.py" ]; then
  mkdir -p $cdir
  echo "LDS: core.py 缺失，保留 xfce4-panel 兜底" >> $cdir/dock.log
  if ! pgrep -x xfce4-panel >/dev/null 2>&1; then
    xfce4-panel >/tmp/xfce4-panel.log 2>&1 &
  fi
  exit 0
fi

export PYTHONPATH="$cdir${PYTHONPATH:+:$PYTHONPATH}"
# 自检只用临时目录 + 只读探测，失败不影响桌面；报告/输出/rc 全部落盘便于真机排查。
# DS-008~011：自检含 X11 事件 API 用例，必须是非阻塞的（XNextEvent 先查 XPending），
# 否则会卡住 startdock.sh，进而让桌面组件在 RT-003 桌面阶段超时。
if [ -f "$cdir/lds/selftest.py" ]; then
  LDS_SELFTEST_REPORT="$cdir/shell-selftest.txt" LDS_SELFTEST_REAL=1 \
    python3 -m lds.selftest >"$cdir/shell-selftest.log" 2>&1
  echo $? > "$cdir/shell-selftest.rc"
fi

pkill -x xfce4-panel 2>/dev/null
# 1.35.0-r1（DS-018-01）：kill 前校验 /proc/<pid>/cmdline，避免 PID 重用误杀无关进程
for f in "$PIDF" "$MBF" "$SUPF"; do
  if [ -f "$f" ]; then
    p=$(cat "$f" 2>/dev/null | head -1 | tr -cd '0-9')
    case "$f" in
      "$PIDF") want='dock.py' ;;
      "$MBF")  want='menubar.py' ;;
      *)       want='lds.supervisor' ;;
    esac
    if [ -n "$p" ] && [ -r "/proc/$p/cmdline" ] && \
       tr '\0' ' ' < "/proc/$p/cmdline" 2>/dev/null | grep -q "$want"; then
      kill "$p" 2>/dev/null
    fi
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
# DS-018：壳层监控进程（纯标准库，无 GTK），只补起崩溃的 Dock / 顶栏，
# 与 start-desktop.sh 的 20s 看门狗互斥（监督进程发现 startdock.sh 在跑就不动手）。
nohup python3 -m lds.supervisor >/dev/null 2>&1 </dev/null &
echo $! > "$SUPF"
sleep 4
tail -6 $cdir/menubar.log 2>/dev/null
tail -12 $cdir/dock.log
