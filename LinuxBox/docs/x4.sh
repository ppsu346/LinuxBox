#!/system/bin/sh
# 导出“活着”的桌面进程的 DBUS 环境到 rootfs 里，供容器内 xfconf-query 使用
exec 2>&1
P=
for d in /proc/[0-9]*; do
  pid=${d#/proc/}
  n=$(cat $d/comm 2>/dev/null)
  case "$n" in xfwm4|xfce4-panel|Xvnc) ;; *) continue ;; esac
  st=$(awk '{print $3}' $d/stat 2>/dev/null)
  [ "$st" = "Z" ] && continue
  P=$pid
  break
done
echo "SRC_PID=$P"
[ -z "$P" ] && exit 1
tr '\0' '\n' < /proc/$P/environ 2>/dev/null \
  | grep -E '^(DISPLAY|DBUS_SESSION_BUS_ADDRESS|XDG_RUNTIME_DIR)=' \
  > files/linux/sys/cachy/root/.penv
cat files/linux/sys/cachy/root/.penv
