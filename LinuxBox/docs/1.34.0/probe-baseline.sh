cd /data/user/0/com.linuxbox.app/files/linux 2>/dev/null || cd files/linux || exit 1
echo "PWD=$(pwd)"
echo "== distro stamp =="
[ -f distro.txt ] && cat distro.txt
echo "== installed flag =="
[ -f installed ] && cat installed
echo "== sys list =="
ls -ld sys/* 2>/dev/null
for f in ubuntu mint cachy; do
  r="sys/$f"
  echo "== $f =="
  [ -d "$r" ] && echo "dir=present" || echo "dir=missing"
  [ -f "$r/usr/bin/bash" ] || [ -f "$r/bin/bash" ] && echo "bash=yes" || echo "bash=no"
  if [ -f "$r/etc/os-release" ]; then
    grep -E '^(NAME|VERSION_ID|PRETTY_NAME)=' "$r/etc/os-release" | head -4
  fi
  [ -f "$r/root/start-desktop.sh" ] && echo "start-desktop=yes" || echo "start-desktop=no"
  [ -f "$r/root/setup-desktop.sh" ] && echo "setup-desktop=yes" || echo "setup-desktop=no"
  [ -f "$r/usr/bin/startxfce4" ] && echo "xfce=yes" || echo "xfce=no"
  if [ -f "$r/usr/bin/Xtigervnc" ] || [ -f "$r/usr/bin/Xvnc" ] || [ -f "$r/usr/bin/vncserver" ]; then echo "vnc=yes"; else echo "vnc=no"; fi
  [ -f "$r/usr/bin/xterm" ] && echo "xterm=yes" || echo "xterm=no"
  [ -f "$r/usr/bin/falkon" ] && echo "falkon=yes" || echo "falkon=no"
  [ -f "$r/usr/bin/chromium" ] && echo "chromium=yes" || echo "chromium=no"
  [ -f "$r/usr/bin/python3" ] && echo "python3=yes" || echo "python3=no"
  [ -d "$r/opt/vscode" ] && echo "vscode=yes" || echo "vscode=no"
  [ -f "$r/usr/bin/blender" ] && echo "blender=yes" || echo "blender=no"
  [ -f "$r/root/.config/linuxbox/geom" ] && echo "geom=$(cat "$r/root/.config/linuxbox/geom" 2>/dev/null)"
  [ -f "$r/root/.config/linuxbox/theme" ] && echo "theme=$(cat "$r/root/.config/linuxbox/theme" 2>/dev/null)"
  [ -f "$r/root/.config/linuxbox/dock.py" ] && echo "dock=yes" || echo "dock=no"
  [ -f "$r/root/.config/linuxbox/menubar.py" ] && echo "menubar=yes" || echo "menubar=no"
  if [ -f "$r/etc/apt/sources.list" ]; then echo "apt_sources=$(grep -v '^#' "$r/etc/apt/sources.list" | grep -c .)"; fi
  if [ -f "$r/etc/pacman.conf" ]; then echo "pacman_conf=yes"; fi
  if [ -d "$r/var/lib/dpkg" ]; then echo "dpkg-db=yes"; fi
  [ -f "$r/var/lib/pacman/db.lck" ] && echo "pacman-lock=YES" || echo "pacman-lock=no"
  ls "$r/var/cache/pacman/pkg"/*.part 2>/dev/null | head -3
  [ -f "$r/etc/resolv.conf" ] && echo "resolv=$(grep -c nameserver "$r/etc/resolv.conf" 2>/dev/null)"
done
echo "== du(kB) =="
du -sk sys/ubuntu sys/mint sys/cachy 2>/dev/null
echo "== rootfs-2404 legacy =="
du -sk rootfs-2404 2>/dev/null
echo "== install.log tail =="
tail -n 15 install.log 2>/dev/null
echo "== logs dir =="
ls -la logs 2>/dev/null || echo "logs dir missing"
