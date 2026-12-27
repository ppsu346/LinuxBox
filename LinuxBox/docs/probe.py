import sys
print("python", sys.version.split()[0])
try:
    import gi
    gi.require_version("Gtk", "3.0")
    from gi.repository import Gtk, Gdk
    print("GTK3 OK", Gtk.get_major_version(), Gtk.get_minor_version())
except Exception as e:
    print("GTK3 FAIL", type(e).__name__, e)
try:
    from gi.repository import Wnck
    print("Wnck OK")
except Exception as e:
    print("Wnck FAIL", type(e).__name__, e)
