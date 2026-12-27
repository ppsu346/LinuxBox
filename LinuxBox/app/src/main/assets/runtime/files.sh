#!/bin/sh
# 掌上Linux 自研文件管理器启动器（Thunar 在 proot 里会白屏，改用 files.py）
exec python3 /root/.config/linuxbox/files.py "$@"
