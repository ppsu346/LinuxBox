#!/bin/sh
export DISPLAY=:1
echo "== client list =="
xprop -root _NET_CLIENT_LIST 2>&1
for id in $(xprop -root _NET_CLIENT_LIST 2>/dev/null | sed 's/.*# //; s/,//g'); do
  n=$(xprop -id "$id" WM_NAME 2>/dev/null | head -1)
  t=$(xprop -id "$id" _NET_WM_WINDOW_TYPE 2>/dev/null | head -1)
  g=$(xwininfo -id "$id" 2>/dev/null | grep -E 'Absolute upper-left|Width|Height' | tr -s ' ')
  echo "$id | $n | $t"
  echo "$g"
done
