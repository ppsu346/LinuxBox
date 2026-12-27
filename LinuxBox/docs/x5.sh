#!/system/bin/sh
# 调试用：$1 = 要执行的命令。绑定与 App 一致（含 /sdcard），当前跑 sys/ubuntu
cd /data/user/0/com.linuxbox.app/files/linux || exit 1
R=sys/ubuntu
export LD_LIBRARY_PATH=$PWD/runtime
export PROOT_NO_SECCOMP=1
export PROOT_TMP_DIR=/data/user/0/com.linuxbox.app/files/tmp
export PROOT_LOADER=$PWD/runtime/proot-loader
export TMPDIR=/data/user/0/com.linuxbox.app/files/tmp
exec $PWD/runtime/proot --link2symlink -0 -r $PWD/$R \
  -b /dev -b /proc -b /sys -b /dev/urandom:/dev/random -b $PWD/$R/tmp:/dev/shm \
  -b /storage/emulated/0:/sdcard \
  -w /root /usr/bin/env -i HOME=/root \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  TERM=xterm-256color LANG=zh_CN.UTF-8 LC_ALL=zh_CN.UTF-8 \
  /bin/bash --login -c "$1"
