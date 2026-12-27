#!/bin/sh
# 1.17.0 验收：平板存储绑定 + 剪贴板桥
echo "--- /sdcard ---"
ls /sdcard 2>&1 | head -8
echo "--- /root/平板存储 ---"
ls /root/平板存储 2>&1 | head -5
echo "--- 写文件到平板存储 ---"
echo "来自 Linux 的测试" > "/sdcard/掌上Linux-写测试.txt" && echo WRITE_OK || echo WRITE_FAIL
ls -l "/sdcard/掌上Linux-写测试.txt" 2>&1
echo "--- clipd ---"
pgrep -af linuxbox-clipd.py | head -3
ls -l /root/.clipboard 2>&1
echo "--- 模拟 App 发送 ---"
mkdir -p /root/.clipboard
printf '剪贴板中文测试 OK 123' > /root/.clipboard/in.txt
date +%s%N > /root/.clipboard/in.sig
sleep 2
export DISPLAY=:1
echo -n "READBACK=["
xclip -selection clipboard -o 2>/dev/null | tr -d '\n'
echo "]"
tail -3 /tmp/clipd.log 2>/dev/null
