#!/bin/bash
# 掌上Linux · Blender 首选项初始化（中文界面 / 平板界面缩放 / 跳过启动画面 / 模拟三键鼠标）
# 由 blender.sh 首次启动时调用，装完软件刷新桌面时也会跑一遍
export HOME=/root
export LANG=zh_CN.UTF-8
export LANGUAGE=zh_CN:zh
export LC_ALL=zh_CN.UTF-8
export XDG_RUNTIME_DIR=/tmp/xdg-runtime
mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null
chmod 700 "$XDG_RUNTIME_DIR" 2>/dev/null
unset WAYLAND_DISPLAY
[ -x /usr/bin/blender ] || exit 0
/usr/bin/blender -b --factory-startup -noaudio --python-expr "import bpy
p = bpy.context.preferences
try:
    p.view.language = 'zh_HANS'
    p.view.use_translate_interface = True
    p.view.ui_scale = 1.25
    p.view.show_splash = False
    p.inputs.use_mouse_emulate_3_button = True
    bpy.ops.wm.save_userpref()
    print('BLENDER_PREFS_OK', p.view.language, p.view.ui_scale, p.view.show_splash)
except Exception as e:
    print('BLENDER_PREFS_FAIL', e)
" 2>&1 | grep -E 'BLENDER_PREFS' || true