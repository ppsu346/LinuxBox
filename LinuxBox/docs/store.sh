#!/bin/bash
# 掌上Linux · 软件商城启动器
export HOME=/root
export USER=root
export LANG=zh_CN.UTF-8
export LANGUAGE=zh_CN:zh
export DISPLAY="${DISPLAY:-:1}"
export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
exec python3 /root/.config/linuxbox/store.py "$@"