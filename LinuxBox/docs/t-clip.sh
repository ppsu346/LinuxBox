#!/bin/sh
export DISPLAY=:1
export LANG=C.UTF-8
printf '测试中文ABC 123\n' > /tmp/c.txt
xclip -selection clipboard -i < /tmp/c.txt &
sleep 2
echo "READ=[$(xclip -selection clipboard -o)]"
echo "BYTES=$(xclip -selection clipboard -o | wc -c)"
