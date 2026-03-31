#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"

if [ -x .venv/bin/python ] && .venv/bin/python -c 'import gi' >/dev/null 2>&1; then
  :
else
  rm -rf .venv
  uv venv --system-site-packages
fi

if ! .venv/bin/python -c 'import gi' >/dev/null 2>&1; then
  cat <<'EOF'
PyGObject (gi) is still not available.
Install the system GTK/PyGObject packages first, then run this script again.

Ubuntu / Debian:
  sudo apt install python3-gi python3-gi-cairo gir1.2-gtk-4.0

Fedora:
  sudo dnf install python3-gobject gtk4

Arch Linux:
  sudo pacman -S python-gobject gtk4

openSUSE:
  sudo zypper install python3-gobject python3-gobject-Gdk typelib-1_0-Gtk-4_0 libgtk-4-1
EOF
  exit 1
fi

exec uv run python app.py "$@"
