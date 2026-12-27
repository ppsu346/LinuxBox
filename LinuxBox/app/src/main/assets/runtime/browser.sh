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

# 1.15.4：首选 Falkon（QtWebEngine）。理由：它是 deb 包、能真全屏、窗口放大后页面会重绘，
# 正好补掉 Epiphany/WebKitGTK 在这块屏上"放大只重绘左上角"的毛病。
if [ -x /usr/bin/falkon ]; then
  export QT_QPA_PLATFORM=xcb
  export QTWEBENGINE_DISABLE_SANDBOX=1
  # 1.22.0：竖屏里页面比窗口还宽、底下一直挂着横向滚动条 —— 根因是 QtWebEngine 自己算出的
  # devicePixelRatio = 5.2（= 500dpi / 96，就是这台 Xvnc 报 mm 尺寸算偏的那个老毛病），
  # 于是 CSS 视口只有 300px 宽：桌面版网页（百度最小宽 1000px）被放大 5 倍再裁掉，
  # 只剩左边一条，横向滚动条永远在。用 Chromium 的 --force-device-scale-factor 把 dpr 钉死，
  # 取 1.25：视口 1280px 够放主流桌面站，字也比 1:1 略大，平板上看着不费劲。
  export QTWEBENGINE_CHROMIUM_FLAGS="--no-sandbox --disable-gpu --disable-dev-shm-usage --disable-features=Translate --force-device-scale-factor=1.25"
  export QT_AUTO_SCREEN_SCALE_FACTOR=0
  export QT_SCALE_FACTOR=1
  export QT_FONT_DPI=96
  export LIBGL_ALWAYS_SOFTWARE=1
  export LANG=${LANG:-zh_CN.UTF-8}
  # 全屏模式下没有标签栏/地址栏遮挡，看着就是"平板浏览器"；会话文件清掉避免每次恢复一堆旧标签
  rm -f /root/.config/falkon/profiles/default/session.dat 2>/dev/null
  exec /usr/bin/falkon -f "$URL"
fi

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
# 1.15.3：26.04 只有 snap 版 chromium/firefox，deb 路只有 WebKitGTK 的 epiphany。
# 它在 proot 里要三件事才能起来并画出来：
#   1) 关掉 WebKit 自己的 bwrap 沙箱（proot 没有 user namespace）；
#   2) 关掉 DMA-BUF 渲染器（没有 DRM 设备）；
#   3) 显式 x11 后端 + 软渲染，否则用 Wayland/GL 时白屏。
for exe in /usr/bin/epiphany /usr/bin/epiphany-browser; do
  if [ -x "$exe" ]; then
    export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1
    export WEBKIT_DISABLE_DMABUF_RENDERER=1
    # 最关键的一条：WebKit 默认用加速合成（GL surface），在这块屏 + Xvnc 上只画第一块矩形，
    # 其余区域透明，看着像"浏览器只占半屏、下面透出桌面"。关掉合成器走软件直绘就整屏正常。
    export WEBKIT_DISABLE_COMPOSITING_MODE=1
    export GTK_A11Y=none
    export GDK_BACKEND=x11
    export LIBGL_ALWAYS_SOFTWARE=1
    # 会话恢复策略默认 always，会把上次的标签全恢复出来（看着像"开了三个一样的标签"）
    if command -v gsettings >/dev/null 2>&1; then
      gsettings set org.gnome.Epiphany restore-session-policy 'crashed' 2>/dev/null || true
      gsettings set org.gnome.Epiphany homepage-url 'https://www.baidu.com' 2>/dev/null || true
      gsettings set org.gnome.Epiphany default-search-engine 'Bing' 2>/dev/null || true
    fi
    # 1.15.3：WebKit 在这个纯软件渲染的 X 会话里只在窗口首次映射时分配绘图面，
    # 事后用 wmctrl 放大不会重绘新区域（表现为"下半屏透出桌面"）。所以这里不强行改窗口尺寸：
    # 就用 epiphany 自己的默认窗口（居中、约占屏幕 42%），任何拖动/放大由用户自己决定。
    "$exe" "$URL" &
    BPID=$!
    wait $BPID
    exit 0
  fi
done

echo "没有可用的浏览器：请先在软件中心安装 chromium / firefox"
exit 1
