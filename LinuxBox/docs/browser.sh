#!/bin/sh
# 掌上Linux · 浏览器启动器
# proot 里没有 user namespace / dev/shm 共享，Chromium 必须带 --no-sandbox 与
# --disable-dev-shm-usage 才能起来（实测 Firefox 的标签进程会被 proot 的 fd 转发搞崩，
# 所以优先用 Chromium）。按可用性依次尝试，找到哪个用哪个。
export DISPLAY=${DISPLAY:-:1}
export HOME=/root
export LIBGL_ALWAYS_SOFTWARE=1
export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
mkdir -p /root/Downloads /root/.config

# 中文界面 + 百度搜索/首页（Chromium 用企业策略写，不需要联网）
POL=/etc/chromium/policies/managed
if [ -d /etc/chromium ] || mkdir -p "$POL" 2>/dev/null; then
  mkdir -p "$POL" 2>/dev/null
  cat > "$POL/linuxbox.json" 2>/dev/null <<'PEOF'
{
  "DefaultSearchProviderEnabled": true,
  "DefaultSearchProviderName": "百度",
  "DefaultSearchProviderKeyword": "baidu.com",
  "DefaultSearchProviderSearchURL": "https://www.baidu.com/s?wd={searchTerms}",
  "DefaultSearchProviderSuggestURL": "https://www.baidu.com/sugrec?prod=pc&wd={searchTerms}",
  "HomepageLocation": "https://www.baidu.com",
  "HomepageIsNewTabPage": false,
  "RestoreOnStartup": 4,
  "RestoreOnStartupURLs": ["https://www.baidu.com"],
  "BookmarkBarEnabled": false,
  "PasswordManagerEnabled": false
}
PEOF
fi

UD=/root/.config/chromium-lb
CRFLAGS="--no-sandbox --test-type --disable-dev-shm-usage --disable-gpu
--force-device-scale-factor=1.3 --start-maximized --no-first-run
--no-default-browser-check --disable-features=Translate,MediaRouter
--user-data-dir=$UD --disable-session-crashed-bubble"

URL="$@"
[ -n "$URL" ] || URL="https://www.baidu.com"

for exe in /usr/bin/chromium /usr/bin/chromium-browser /usr/bin/google-chrome-stable; do
  if [ -x "$exe" ]; then
    # shellcheck disable=SC2086
    exec "$exe" $CRFLAGS "$URL"
  fi
done

# 退路：Firefox（标签进程在 proot 里会崩，但主界面能用）
if [ -x /usr/lib/firefox/firefox ] || [ -x /usr/bin/firefox ]; then
  export MOZ_DISABLE_CONTENT_SANDBOX=1 MOZ_DISABLE_GMP_SANDBOX=1
  export MOZ_DISABLE_RDD_SANDBOX=1 MOZ_DISABLE_GPU_SANDBOX=1 MOZ_X11_EGL=0
  PROF=/root/.mozilla/firefox/linuxbox
  mkdir -p "$PROF"
  FIREFOX=/usr/lib/firefox/firefox
  [ -x "$FIREFOX" ] || FIREFOX=/usr/bin/firefox
  exec "$FIREFOX" -profile "$PROF" --new-instance "$@"
fi

# 再退一步：epiphany（WebKitGTK，apt 系统上一般是真 deb）
for exe in /usr/bin/epiphany /usr/bin/epiphany-browser /usr/bin/midori; do
  if [ -x "$exe" ]; then
    exec "$exe" "$@"
  fi
done

echo "没有可用的浏览器：请先在软件中心安装 chromium / firefox"
exit 1
