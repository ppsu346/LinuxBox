#!/bin/sh
# 掌上Linux · Blender 启动器（平板 / proot / 软件渲染适配）
# 1.14.0：桌面图标、Dock「3D」图标、软件商城「打开」按钮都走这里
export HOME=/root
export LANG=zh_CN.UTF-8
export LANGUAGE=zh_CN:zh
export LC_ALL=zh_CN.UTF-8
# Blender 5.x 的 GHOST 启动时会先探 Wayland：没有 XDG_RUNTIME_DIR 时探测会直接段错误崩溃
# （日志里是 GHOST/Wayland: error: XDG_RUNTIME_DIR is invalid or not set）。给一个空的私有目录
# 让它干净地失败并回退到 X11（Xvnc 的 DISPLAY=:1）。
export XDG_RUNTIME_DIR=/tmp/xdg-runtime
mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null
chmod 700 "$XDG_RUNTIME_DIR" 2>/dev/null
unset WAYLAND_DISPLAY
export DISPLAY="${DISPLAY:-:1}"
# 平板没有 GPU 直通：强制 Mesa llvmpipe 软件 OpenGL；8 核里留 2 核给桌面 / VNC / 输入
export LIBGL_ALWAYS_SOFTWARE=1
export GALLIUM_DRIVER=llvmpipe
export LP_NUM_THREADS="${LP_NUM_THREADS:-6}"
# 首次运行：写好中文界面 / 1.25 界面缩放 / 跳过启动画面 / 模拟三键鼠标
PREFS=/root/.config/blender/5.0/config/userpref.blend
if [ ! -f "$PREFS" ] && [ -x /root/blender-init.sh ]; then
  sh /root/blender-init.sh >/dev/null 2>&1
fi
exec /usr/bin/blender -noaudio "$@"