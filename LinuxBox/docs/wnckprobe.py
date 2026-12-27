import gi
gi.require_version("Gtk", "3.0")
from gi.repository import Gtk
gi.require_version("Wnck", "3.0")
from gi.repository import Wnck

Wnck.set_client_type(Wnck.ClientType.PAGER)
s = Wnck.Screen.get_default()
s.force_update()
ok = {int(Wnck.WindowType.NORMAL), int(Wnck.WindowType.DIALOG),
      int(Wnck.WindowType.MODAL_DIALOG), int(Wnck.WindowType.UTILITY)}
print("allowed", ok)
for w in s.get_windows():
    wt = int(w.get_window_type())
    print(repr(w.get_name()), "type=", wt, "skip=", w.is_skip_tasklist(),
          "pass=", (wt in ok) and not w.is_skip_tasklist())
