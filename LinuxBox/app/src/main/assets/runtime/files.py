#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""掌上Linux · 文件管理器（自研 GTK3，替代在 proot 里会白屏卡死的 Thunar）

为什么不直接用 Thunar：本机 CachyOS 里 `thunar` 客户端进程会卡在初始化
（窗口画出来但客户区永远空白、CPU 空转），桌面图标点开后只能看到白窗。
这个文件管理器只依赖 python3-gi + GTK3（三套系统都自带），
中文界面、深色风格、跟软件商城同一套视觉（主色 #F88825）。

功能：
  · 左侧快捷位置：主目录 / 桌面 / 下载 / 文档 / 根目录
  · 右侧图标+列表视图，单点击选中、双击进入目录 / 打开文件
  · 打开文件走 xdg-open；.desktop 走 gio launch；脚本直接执行
  · 新建文件夹、重命名、删除、在此打开终端、刷新、显示隐藏文件
  · 顶部路径栏可点面包屑回上级，也可切到“手输路径”
"""
import os
import shutil
import subprocess
import sys

try:
    import gi

    gi.require_version("Gtk", "3.0")
    gi.require_version("Gdk", "3.0")
    from gi.repository import Gtk, Gdk, Gio, GLib, Pango
except Exception as exc:  # pragma: no cover
    sys.stderr.write("需要 python3-gi / GTK3：%s\n" % exc)
    sys.exit(2)

HOME = os.path.expanduser("~")
CONF_DIR = os.path.join(HOME, ".config", "linuxbox")
ACCENT = "#F88825"
try:
    with open(os.path.join(CONF_DIR, "accent"), "r", encoding="utf-8") as f:
        ACCENT = f.read().strip() or ACCENT
except Exception:
    pass

CSS = """
window { background-color: #0e1016; }
headerbar {
  background: #12141b; background-image: none; border: none;
  border-bottom: 1px solid rgba(255,255,255,0.07);
  min-height: 70px; padding: 0 12px; box-shadow: none;
}
headerbar .fm-title { color: #ffffff; font-size: 13pt; font-weight: 700; }
headerbar .fm-path { color: #8b93a3; font-size: 9.5pt; }
button.fm-btn {
  background: #1b1f29; color: #d6dbe5; border: 1px solid rgba(255,255,255,0.10);
  border-radius: 16px; padding: 0 16px; min-height: 40px; font-size: 10pt;
  box-shadow: none; text-shadow: none; margin-right: 8px;
}
button.fm-btn:hover { background: #232836; }
button.fm-btn-accent {
  background: ACCENTPLACEHOLDER; color: #16181f; border: none; font-weight: 700;
}
.sidebar { background: #0b0d12; border-right: 1px solid rgba(255,255,255,0.06); }
.sidebar .place {
  color: #c9d0dc; font-size: 11pt; padding: 12px 16px; border-radius: 12px;
}
.sidebar .place:hover { background: #171a23; }
.sidebar .place-active { background: #1d2230; color: #ffffff; }
list.row { background: transparent; }
row.fm-row {
  background: transparent; border-radius: 12px; padding: 4px 10px; min-height: 52px;
}
row.fm-row:hover { background: #161922; }
row.fm-row:selected { background: #20263a; }
window list label.fm-name, row.fm-row label.fm-name { color: #eef1f6; font-size: 11pt; }
label.fm-name { color: #eef1f6; font-size: 11pt; }
window list label.fm-meta, row.fm-row label.fm-meta { color: #97a0b0; font-size: 9pt; }
label.fm-meta { color: #97a0b0; font-size: 9pt; }
label.fm-head { color: #8b93a3; font-size: 9pt; font-weight: 700; }
label.empty { color: #6d7687; font-size: 11pt; }
statusbar { background: #0b0d12; border-top: 1px solid rgba(255,255,255,0.06); }
statusbar label { color: #8b93a3; font-size: 9.5pt; padding: 4px 14px; }
""".replace("ACCENTPLACEHOLDER", ACCENT)


def human_size(n):
    try:
        n = float(n)
    except Exception:
        return ""
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024 or unit == "TB":
            return ("%d %s" % (n, unit)) if unit == "B" else ("%.1f %s" % (n, unit))
        n /= 1024.0
    return ""


def run_async(argv, cwd=None):
    try:
        subprocess.Popen(
            argv,
            cwd=cwd,
            env=os.environ.copy(),
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        return True
    except Exception:
        return False


class FilesWindow(Gtk.Window):
    def __init__(self, start=None):
        super().__init__(title="文件管理器")
        self.set_default_size(1560, 980)
        self.set_border_width(0)
        self.show_hidden = False
        self.current = os.path.abspath(start or HOME)

        prov = Gtk.CssProvider()
        prov.load_from_data(CSS.encode("utf-8"))
        Gtk.StyleContext.add_provider_for_screen(
            Gdk.Screen.get_default(), prov, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION
        )

        self.icon_theme = Gtk.IconTheme.get_default()
        self._entries = {}
        self._build_ui()
        self.load_dir(self.current)

    # ------------------------------------------------------------ 界面
    def _build_ui(self):
        head = Gtk.HeaderBar()
        head.set_show_close_button(True)
        head.set_title("文件管理器")

        self.btn_up = self._head_button("↑ 上级", self.on_up)
        self.btn_home = self._head_button("主目录", lambda *_: self.load_dir(HOME))
        self.btn_refresh = self._head_button("刷新", lambda *_: self.load_dir(self.current))
        self.btn_newdir = self._head_button("新建文件夹", self.on_new_folder)
        self.btn_hidden = self._head_button("显示隐藏", self.on_toggle_hidden)
        for b in (self.btn_up, self.btn_home, self.btn_refresh,
                  self.btn_newdir, self.btn_hidden):
            head.pack_start(b)

        self.path_label = Gtk.Label(label="")
        self.path_label.get_style_context().add_class("fm-path")
        self.path_label.set_ellipsize(Pango.EllipsizeMode.MIDDLE)
        self.path_label.set_max_width_chars(70)
        head.set_custom_title(self.path_label)
        self.set_titlebar(head)
        # 1.15.2：X 窗口名固定为应用名，不要跟着路径跑 —— 顶栏原来显示成 "/root"，
        # 路径本身已经在标题栏中间的自定义标签里了。
        self.set_title("文件管理器")

        root = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL)
        self.add(root)

        # 左：快捷位置
        side = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
        side.get_style_context().add_class("sidebar")
        side.set_size_request(240, -1)
        self.place_labels = {}
        for name, path in (
            ("主目录", HOME),
            ("桌面", os.path.join(HOME, "Desktop")),
            ("下载", os.path.join(HOME, "Downloads")),
            ("文档", os.path.join(HOME, "Documents")),
            ("图片", os.path.join(HOME, "Pictures")),
            ("根目录", "/"),
        ):
            if not os.path.isdir(path):
                continue
            lbl = Gtk.Label(label=name, xalign=0)
            lbl.get_style_context().add_class("place")
            ev = Gtk.EventBox()
            ev.add(lbl)
            ev.connect("button-press-event", self._on_place_click, path)
            side.pack_start(ev, False, False, 0)
            self.place_labels[path] = lbl
        side.pack_start(Gtk.Label(label=""), True, True, 0)
        root.pack_start(side, False, False, 0)

        # 右：文件列表
        right = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        root.pack_start(right, True, True, 0)

        scroller = Gtk.ScrolledWindow()
        scroller.set_policy(Gtk.PolicyType.AUTOMATIC, Gtk.PolicyType.AUTOMATIC)
        right.pack_start(scroller, True, True, 0)

        self.listbox = Gtk.ListBox()
        self.listbox.get_style_context().add_class("row")
        self.listbox.set_selection_mode(Gtk.SelectionMode.SINGLE)
        self.listbox.set_activate_on_single_click(False)
        self.listbox.connect("row-activated", self.on_row_activated)
        scroller.add(self.listbox)

        bar = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        bar.get_style_context().add_class("sidebar")
        bar.set_border_width(8)
        for text, cb in (
            ("打开", self.on_open_selected),
            ("重命名", self.on_rename),
            ("删除", self.on_delete),
            ("在此打开终端", self.on_terminal),
            ("在画面中显示", self.on_reveal),
        ):
            b = Gtk.Button(label=text)
            b.get_style_context().add_class("fm-btn")
            b.connect("clicked", cb)
            bar.pack_start(b, False, False, 0)
        self.status = Gtk.Label(label="")
        self.status.set_xalign(1)
        pass
        bar.pack_end(self.status, False, False, 6)
        right.pack_start(bar, False, False, 0)

        self.show_all()

    def _head_button(self, text, cb):
        b = Gtk.Button(label=text)
        b.get_style_context().add_class("fm-btn")
        b.connect("clicked", cb)
        return b

    # ------------------------------------------------------------ 目录
    def load_dir(self, path):
        path = os.path.abspath(path)
        if not os.path.isdir(path):
            self.set_status("目录不存在：%s" % path)
            return
        self.current = path
        self.path_label.set_text(path)
        for child in self.listbox.get_children():
            self.listbox.remove(child)
        self._entries.clear()

        try:
            entries = list(os.scandir(path))
        except PermissionError:
            self.set_status("没有读取权限：%s" % path)
            return
        except Exception as exc:
            self.set_status("打开失败：%s" % exc)
            return

        def key(e):
            try:
                isdir = e.is_dir()
            except Exception:
                isdir = False
            return (0 if isdir else 1, e.name.lower())

        rows = 0
        for entry in sorted(entries, key=key):
            if not self.show_hidden and entry.name.startswith("."):
                continue
            self.listbox.add(self._make_row(entry))
            rows += 1
        self.listbox.show_all()
        self.set_status("%d 个条目 · 双击打开" % rows)

        for p, lbl in self.place_labels.items():
            ctx = lbl.get_style_context()
            if p == path:
                ctx.add_class("place-active")
            else:
                ctx.remove_class("place-active")

    def _make_row(self, entry):
        row = Gtk.ListBoxRow()
        row.get_style_context().add_class("fm-row")
        self._entries[row] = entry
        box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=14)
        box.set_border_width(2)

        try:
            isdir = entry.is_dir()
        except Exception:
            isdir = False

        icon_name = self._icon_for(entry, isdir)
        try:
            icon = Gtk.Image.new_from_icon_name(icon_name, Gtk.IconSize.DND)
        except Exception:
            icon = Gtk.Image.new_from_icon_name("text-x-generic", Gtk.IconSize.DND)
        icon.set_pixel_size(34)
        box.pack_start(icon, False, False, 0)

        name = Gtk.Label(xalign=0)
        name.get_style_context().add_class("fm-name")
        name.set_markup('<span foreground="#eef1f6" size="12500">%s</span>'
                        % GLib.markup_escape_text(entry.name))
        name.set_ellipsize(Pango.EllipsizeMode.END)
        box.pack_start(name, True, True, 0)

        meta = ""
        if not isdir:
            try:
                meta = human_size(entry.stat().st_size)
            except Exception:
                meta = ""
        meta_lbl = Gtk.Label(xalign=1)
        meta_lbl.get_style_context().add_class("fm-meta")
        meta_lbl.set_markup('<span foreground="#8b93a3" size="10000">%s</span>'
                            % GLib.markup_escape_text(meta))
        meta_lbl.set_size_request(110, -1)
        box.pack_start(meta_lbl, False, False, 0)

        row.add(box)
        return row

    def _icon_for(self, entry, isdir):
        if isdir:
            return "folder"
        name = entry.name.lower()
        if name.endswith(".desktop"):
            return "application-x-executable"
        table = (
            ((".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".svg"), "image-x-generic"),
            ((".mp4", ".mkv", ".avi", ".mov", ".webm"), "video-x-generic"),
            ((".mp3", ".wav", ".flac", ".ogg", ".m4a"), "audio-x-generic"),
            ((".zip", ".tar", ".gz", ".xz", ".7z", ".zst", ".bz2"), "package-x-generic"),
            ((".py", ".js", ".ts", ".java", ".c", ".cpp", ".rs", ".go", ".sh"), "text-x-script"),
            ((".txt", ".md", ".json", ".yml", ".yaml", ".toml", ".conf", ".log"), "text-x-generic"),
            ((".pdf",), "application-pdf"),
        )
        for exts, icon in table:
            if name.endswith(exts):
                return icon
        return "text-x-generic"

    def set_status(self, text):
        self.status.set_markup('<span foreground="#8b93a3">%s</span>'
                               % GLib.markup_escape_text(text))

    @staticmethod
    def _rgba(spec):
        c = Gdk.RGBA()
        c.parse(spec)
        return c

    # ------------------------------------------------------------ 事件
    def _on_place_click(self, widget, event, path):
        if event.button == 1:
            self.load_dir(path)
        return False

    def selected_entry(self):
        row = self.listbox.get_selected_row()
        if row is None:
            return None
        return self._entries.get(row)

    def on_row_activated(self, _lb, row):
        entry = self._entries.get(row)
        if entry is not None:
            self._activate(entry)

    def on_open_selected(self, *_):
        entry = self.selected_entry()
        if entry is not None:
            self._activate(entry)

    def _activate(self, entry):
        path = entry.path
        try:
            if entry.is_dir():
                self.load_dir(path)
                return
        except Exception:
            pass
        name = entry.name.lower()
        if name.endswith(".desktop"):
            if not run_async(["gio", "launch", path]):
                run_async(["xdg-open", path])
            return
        if os.access(path, os.X_OK) and shutil.which("xterm"):
            run_async(["xterm", "-e", path])
            return
        if not run_async(["xdg-open", path]):
            self.set_status("打不开这个文件：%s" % entry.name)

    def on_up(self, *_):
        parent = os.path.dirname(self.current.rstrip("/")) or "/"
        self.load_dir(parent)

    def on_toggle_hidden(self, *_):
        self.show_hidden = not self.show_hidden
        self.btn_hidden.set_label("隐藏文件" if self.show_hidden else "显示隐藏")
        self.load_dir(self.current)

    def _ask(self, title, text, default=""):
        dlg = Gtk.Dialog(title=title, transient_for=self, modal=True)
        dlg.set_default_size(560, -1)
        dlg.add_buttons("取消", Gtk.ResponseType.CANCEL, "确定", Gtk.ResponseType.OK)
        box = dlg.get_content_area()
        box.set_border_width(16)
        lbl = Gtk.Label(label=text, xalign=0)
        box.add(lbl)
        ent = Gtk.Entry()
        ent.set_text(default)
        ent.set_activates_default(True)
        box.add(ent)
        dlg.set_default_response(Gtk.ResponseType.OK)
        dlg.show_all()
        resp = dlg.run()
        value = ent.get_text().strip()
        dlg.destroy()
        return value if resp == Gtk.ResponseType.OK else None

    def on_new_folder(self, *_):
        name = self._ask("新建文件夹", "文件夹名称：", "新建文件夹")
        if not name:
            return
        target = os.path.join(self.current, name)
        try:
            os.makedirs(target, exist_ok=False)
            self.load_dir(self.current)
            self.set_status("已创建 %s" % name)
        except Exception as exc:
            self.set_status("创建失败：%s" % exc)

    def on_rename(self, *_):
        entry = self.selected_entry()
        if entry is None:
            return
        name = self._ask("重命名", "新名称：", entry.name)
        if not name or name == entry.name:
            return
        try:
            os.rename(entry.path, os.path.join(self.current, name))
            self.load_dir(self.current)
        except Exception as exc:
            self.set_status("重命名失败：%s" % exc)

    def on_delete(self, *_):
        entry = self.selected_entry()
        if entry is None:
            return
        dlg = Gtk.MessageDialog(
            transient_for=self, modal=True, message_type=Gtk.MessageType.WARNING,
            buttons=Gtk.ButtonsType.OK_CANCEL, text="确定删除？",
        )
        dlg.format_secondary_text(entry.name)
        resp = dlg.run()
        dlg.destroy()
        if resp != Gtk.ResponseType.OK:
            return
        try:
            if entry.is_dir():
                shutil.rmtree(entry.path)
            else:
                os.remove(entry.path)
            self.load_dir(self.current)
        except Exception as exc:
            self.set_status("删除失败：%s" % exc)

    def on_terminal(self, *_):
        term = shutil.which("xterm") or shutil.which("xfce4-terminal")
        if not term:
            self.set_status("没找到终端程序")
            return
        run_async([term], cwd=self.current)

    def on_reveal(self, *_):
        entry = self.selected_entry()
        if entry is not None:
            os.system("xdg-open '%s' >/dev/null 2>&1 &" % entry.path)


def main():
    start = sys.argv[1] if len(sys.argv) > 1 else HOME
    if start and not os.path.isabs(start):
        start = os.path.join(HOME, start)
    win = FilesWindow(start)
    win.connect("destroy", Gtk.main_quit)
    win.maximize()
    win.show_all()
    Gtk.main()


if __name__ == "__main__":
    main()
