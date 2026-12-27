#!/bin/sh
# 剪贴板桥验收：模拟 App 侧写入 → clipd 持有选区 → 读回
mkdir -p /root/.clipboard
printf '剪贴板中文测试 OK 123 ✅' > /root/.clipboard/in.txt
date +%s%N > /root/.clipboard/in.sig
sleep 2
export DISPLAY=:1
echo -n "READBACK=["
xclip -selection clipboard -o 2>/dev/null | tr -d '\n'
echo "]"
echo "BYTES=$(wc -c < /root/.clipboard/in.txt)"
tail -3 /tmp/clipd.log 2>/dev/null
