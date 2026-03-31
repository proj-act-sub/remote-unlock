#!/usr/bin/env python3
"""QR-based desktop unlock companion with a GTK4/Libadwaita UI.

This app shows a QR code that opens a phone-friendly web page on your local
network. The phone page sends a one-time unlock signal back to the desktop.

Default behavior:
- Generates a fresh session token on launch.
- Binds a small HTTP server on 0.0.0.0 at a random free port.
- Shows a QR code and a copyable URL in the desktop window.
- Accepts a single unlock request from the phone page.
- Optionally runs an unlock command after the request is accepted.

Security model:
- The QR contains an unguessable one-time token.
- The unlock endpoint only accepts that token once.
- All communication is local network only.

Environment variables:
- UNLOCK_COMMAND: optional shell command to run after unlock is accepted.
  Example: loginctl unlock-session "$XDG_SESSION_ID"
- UNLOCK_TITLE: optional window title.
- UNLOCK_NAME: optional human-readable device name shown on the phone page.
"""

from __future__ import annotations

import argparse
import html
import json
import os
import secrets
import shlex
import socket
import subprocess
import sys
import threading
import time
from dataclasses import dataclass, field
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Callable, Optional
from urllib.parse import parse_qs, urlparse

try:
    import gi
except Exception as exc:  # pragma: no cover - imported at runtime
    raise SystemExit(f"PyGObject (gi) is required: {exc}")

try:
    gi.require_version("Gtk", "4.0")
    gi.require_version("Adw", "1")
    gi.require_version("GdkPixbuf", "2.0")
except ValueError as exc:  # pragma: no cover - imported at runtime
    raise SystemExit(f"GTK4 / Libadwaita are required: {exc}")

from gi.repository import Adw, Gdk, GdkPixbuf, Gio, GLib, Gtk

try:
    import qrcode
    from PIL import Image
except Exception as exc:  # pragma: no cover - imported at runtime
    raise SystemExit(f"qrcode and Pillow are required: {exc}")

APP_TITLE = os.environ.get("UNLOCK_TITLE", "Desktop QR Unlock")
DEVICE_NAME = os.environ.get("UNLOCK_NAME", socket.gethostname() or "Desktop")
DEFAULT_BIND_HOST = "0.0.0.0"
DEFAULT_PORT = 0  # random free port


@dataclass
class SessionState:
    token: str
    device_name: str
    created_at: float = field(default_factory=time.time)
    unlocked: bool = False
    unlock_count: int = 0
    last_message: str = "Waiting for phone to scan the QR code."
    last_error: str = ""
    lock: threading.Lock = field(default_factory=threading.Lock)
    on_unlock: Optional[Callable[[str], None]] = None

    def public_status(self) -> dict:
        with self.lock:
            return {
                "device_name": self.device_name,
                "created_at": self.created_at,
                "unlocked": self.unlocked,
                "unlock_count": self.unlock_count,
                "last_message": self.last_message,
                "last_error": self.last_error,
            }

    def set_message(self, msg: str) -> None:
        with self.lock:
            self.last_message = msg
            self.last_error = ""

    def set_error(self, msg: str) -> None:
        with self.lock:
            self.last_error = msg
            self.last_message = msg

    def accept_unlock(self, source: str) -> bool:
        with self.lock:
            if self.unlocked:
                self.last_message = "Unlock already granted."
                return False
            self.unlocked = True
            self.unlock_count += 1
            self.last_message = f"Unlock request accepted from {source}."
            self.last_error = ""

        callback = self.on_unlock
        if callback is not None:
            callback(source)
        return True


def generate_token() -> str:
    return secrets.token_urlsafe(24)


def get_local_ip() -> str:
    """Best-effort local IP address for the QR code."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.connect(("8.8.8.8", 80))
            return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"


class UnlockRequestHandler(BaseHTTPRequestHandler):
    server_version = "DesktopQRUnlock/2.0"

    @property
    def state(self) -> SessionState:
        return self.server.state  # type: ignore[attr-defined]

    def log_message(self, fmt: str, *args) -> None:  # silence noisy logs
        return

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path
        if path in ("/", "/index.html"):
            params = parse_qs(parsed.query)
            token = params.get("token", [self.state.token])[0]
            self._send_html(self.render_phone_page(token))
            return
        if path == "/status":
            self._send_json(self.state.public_status())
            return
        if path == "/healthz":
            self._send_plain("ok")
            return
        self.send_error(HTTPStatus.NOT_FOUND, "Not found")

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path != "/unlock":
            self.send_error(HTTPStatus.NOT_FOUND, "Not found")
            return

        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(length).decode("utf-8", "replace")
        content_type = self.headers.get("Content-Type", "")
        token = ""
        if "application/json" in content_type:
            try:
                payload = json.loads(raw or "{}")
            except json.JSONDecodeError:
                payload = {}
            token = str(payload.get("token", ""))
        else:
            form = parse_qs(raw)
            token = form.get("token", [""])[0]

        if not token:
            self._send_json({"ok": False, "error": "Missing token"}, status=HTTPStatus.BAD_REQUEST)
            return

        if token != self.state.token:
            self.state.set_error("Invalid unlock token received.")
            self._send_json({"ok": False, "error": "Invalid token"}, status=HTTPStatus.FORBIDDEN)
            return

        accepted = self.state.accept_unlock(self.client_address[0])
        if accepted:
            self._send_json({"ok": True, "message": "Desktop unlock accepted"})
        else:
            self._send_json({"ok": True, "message": "Already unlocked"})

    def _send_plain(self, text: str, status: HTTPStatus = HTTPStatus.OK) -> None:
        data = text.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _send_json(self, payload: dict, status: HTTPStatus = HTTPStatus.OK) -> None:
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _send_html(self, html_text: str, status: HTTPStatus = HTTPStatus.OK) -> None:
        data = html_text.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def render_phone_page(self, token: str) -> str:
        device = html.escape(self.state.device_name)
        token_escaped = html.escape(token)
        status_json = html.escape(json.dumps(self.state.public_status()))
        return f"""<!doctype html>
<html lang=\"en\">
<head>
  <meta charset=\"utf-8\">
  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">
  <title>Unlock {device}</title>
  <style>
    :root {{ color-scheme: light dark; }}
    body {{ font-family: system-ui, sans-serif; margin: 0; padding: 1.25rem; line-height: 1.45; }}
    main {{ max-width: 34rem; margin: 0 auto; }}
    .card {{ border: 1px solid rgba(127,127,127,.35); border-radius: 1rem; padding: 1rem; }}
    button {{ font: inherit; padding: .85rem 1.1rem; border-radius: .75rem; border: 0; cursor: pointer; }}
    button.primary {{ width: 100%; font-size: 1.05rem; font-weight: 600; }}
    .ok {{ padding: .8rem 1rem; border-radius: .75rem; margin-top: 1rem; }}
    code {{ word-break: break-all; }}
    .muted {{ opacity: .75; }}
  </style>
</head>
<body>
  <main>
    <h1>Unlock {device}</h1>
    <p class=\"muted\">This page was opened from the QR code on the desktop.</p>
    <section class=\"card\">
      <p>Press the button below to send the unlock signal back to the desktop.</p>
      <button class=\"primary\" id=\"unlock\">Unlock desktop</button>
      <div id=\"result\" class=\"ok\" hidden></div>
      <p class=\"muted\">Token: <code>{token_escaped}</code></p>
      <p class=\"muted\">Status snapshot: <code id=\"status\">{status_json}</code></p>
    </section>
  </main>
  <script>
    const token = {json.dumps(token)};
    const btn = document.getElementById('unlock');
    const result = document.getElementById('result');
    const status = document.getElementById('status');
    btn.addEventListener('click', async () => {{
      btn.disabled = true;
      result.hidden = false;
      result.textContent = 'Sending unlock request...';
      try {{
        const resp = await fetch('/unlock', {{
          method: 'POST',
          headers: {{ 'Content-Type': 'application/json' }},
          body: JSON.stringify({{ token }})
        }});
        const data = await resp.json();
        status.textContent = JSON.stringify(data, null, 2);
        if (data.ok) {{
          result.textContent = 'Unlock accepted. You can return to the desktop now.';
        }} else {{
          result.textContent = data.error || 'Unlock failed.';
          btn.disabled = false;
        }}
      }} catch (err) {{
        result.textContent = 'Network error: ' + err;
        btn.disabled = false;
      }}
    }});
  </script>
</body>
</html>"""


class UnlockServer(ThreadingHTTPServer):
    def __init__(self, server_address, RequestHandlerClass, state: SessionState):
        super().__init__(server_address, RequestHandlerClass)
        self.state = state


class DesktopUnlockController:
    def __init__(self, bind_host: str, unlock_command: list[str]):
        self.bind_host = bind_host
        self.unlock_command = unlock_command
        self.server: Optional[UnlockServer] = None
        self.server_thread: Optional[threading.Thread] = None
        self.server_port: Optional[int] = None
        self.local_ip = get_local_ip()
        self.state = SessionState(token=generate_token(), device_name=DEVICE_NAME)
        self.state.on_unlock = self._on_unlock_from_network

    def start(self) -> None:
        self.server = UnlockServer((self.bind_host, 0), UnlockRequestHandler, self.state)
        self.server_port = int(self.server.server_address[1])
        self.server_thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.server_thread.start()

    def stop(self) -> None:
        if self.server is not None:
            self.server.shutdown()
            self.server.server_close()
            self.server = None

    @property
    def url(self) -> str:
        if self.server_port is None:
            return ""
        return f"http://{self.local_ip}:{self.server_port}/?token={self.state.token}"

    def refresh_session(self) -> None:
        if self.state.unlocked:
            raise RuntimeError("The current session is already unlocked.")
        self.state = SessionState(token=generate_token(), device_name=DEVICE_NAME)
        self.state.on_unlock = self._on_unlock_from_network
        if self.server is not None:
            self.server.state = self.state

    def _on_unlock_from_network(self, source: str) -> None:
        self._handle_unlock(source)

    def _handle_unlock(self, source: str) -> None:
        self._run_unlock_command()

    def _run_unlock_command(self) -> None:
        if not self.unlock_command:
            self.state.set_message(
                "Unlock accepted, but no unlock command is configured."
            )
            return

        def worker() -> None:
            try:
                proc = subprocess.run(
                    self.unlock_command,
                    check=False,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    timeout=10,
                )
                msg = f"Unlock command finished with exit code {proc.returncode}."
                if proc.stdout:
                    msg += f" Stdout: {proc.stdout.strip()}"
                if proc.stderr:
                    msg += f" Stderr: {proc.stderr.strip()}"
            except FileNotFoundError:
                msg = f"Unlock command not found: {self.unlock_command[0]}"
            except subprocess.TimeoutExpired:
                msg = "Unlock command timed out."
            except Exception as exc:
                msg = f"Unlock command failed: {exc}"

            self.state.set_message(msg)

        threading.Thread(target=worker, daemon=True).start()


class DesktopUnlockWindow(Adw.ApplicationWindow):
    def __init__(self, app: Adw.Application, controller: DesktopUnlockController):
        super().__init__(application=app, title=APP_TITLE)
        self.controller = controller
        self.set_default_size(760, 860)
        self.set_resizable(True)

        self._qr_texture: Optional[Gdk.Texture] = None
        self._clipboard = None

        self.url_entry = Gtk.Entry(editable=False, hexpand=True)
        self.status_label = Gtk.Label(xalign=0, wrap=True)
        self.status_label.add_css_class("title-4")
        self.detail_buffer = Gtk.TextBuffer()
        self.detail_view = Gtk.TextView(buffer=self.detail_buffer)
        self.detail_view.set_editable(False)
        self.detail_view.set_monospace(True)
        self.detail_view.set_vexpand(True)
        self.qr_picture = Gtk.Picture()
        self.qr_picture.set_size_request(360, 360)
        self.qr_picture.set_can_shrink(True)

        self._build_ui()
        self._refresh_content()
        GLib.timeout_add(250, self._poll_state)

        self.connect("close-request", self._on_close_request)

    def _build_ui(self) -> None:
        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=18)
        root.set_margin_top(24)
        root.set_margin_bottom(24)
        root.set_margin_start(24)
        root.set_margin_end(24)

        title = Gtk.Label(label=APP_TITLE, xalign=0)
        title.add_css_class("title-1")

        subtitle = Gtk.Label(
            label="Scan the QR with your phone, open the page, and tap Unlock desktop.",
            xalign=0,
            wrap=True,
        )
        subtitle.add_css_class("dim-label")

        root.append(title)
        root.append(subtitle)

        card = Adw.Clamp(maximum_size=680, tightening_threshold=560)
        card_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14)
        card.set_child(card_box)

        grid = Gtk.Grid(column_spacing=12, row_spacing=10)
        grid.set_column_homogeneous(False)

        device_label = Gtk.Label(label="Device:", xalign=0)
        ip_label = Gtk.Label(label="Local IP:", xalign=0)
        url_label = Gtk.Label(label="URL:", xalign=0)

        self.device_value = Gtk.Label(label=DEVICE_NAME, xalign=0)
        self.ip_value = Gtk.Label(label=self.controller.local_ip, xalign=0)
        self.url_entry.set_hexpand(True)

        grid.attach(device_label, 0, 0, 1, 1)
        grid.attach(self.device_value, 1, 0, 1, 1)
        grid.attach(ip_label, 0, 1, 1, 1)
        grid.attach(self.ip_value, 1, 1, 1, 1)
        grid.attach(url_label, 0, 2, 1, 1)

        url_row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        url_row.append(self.url_entry)
        copy_btn = Gtk.Button(label="Copy")
        copy_btn.connect("clicked", self.copy_url)
        url_row.append(copy_btn)
        grid.attach(url_row, 1, 2, 1, 1)
        grid.set_hexpand(True)
        grid.set_vexpand(False)

        card_box.append(grid)

        qr_frame = Gtk.Frame()
        qr_frame.set_margin_top(4)
        qr_frame.set_margin_bottom(4)
        qr_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=0)
        qr_box.set_margin_top(16)
        qr_box.set_margin_bottom(16)
        qr_box.set_margin_start(16)
        qr_box.set_margin_end(16)
        qr_box.append(self.qr_picture)
        qr_frame.set_child(qr_box)
        card_box.append(qr_frame)

        action_row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        refresh_btn = Gtk.Button(label="Refresh QR")
        refresh_btn.connect("clicked", self.on_refresh_session)
        open_btn = Gtk.Button(label="Open phone page")
        open_btn.connect("clicked", self.open_phone_page)
        quit_btn = Gtk.Button(label="Quit")
        quit_btn.connect("clicked", self._on_quit_clicked)
        action_row.append(refresh_btn)
        action_row.append(open_btn)
        spacer = Gtk.Box()
        spacer.set_hexpand(True)
        action_row.append(spacer)
        action_row.append(quit_btn)
        card_box.append(action_row)

        status_heading = Gtk.Label(label="Status:", xalign=0)
        status_heading.add_css_class("heading")
        self.status_label.add_css_class("wrap")
        card_box.append(status_heading)
        card_box.append(self.status_label)

        details_heading = Gtk.Label(label="Details:", xalign=0)
        details_heading.add_css_class("heading")
        card_box.append(details_heading)

        scroller = Gtk.ScrolledWindow()
        scroller.set_policy(Gtk.PolicyType.AUTOMATIC, Gtk.PolicyType.AUTOMATIC)
        scroller.set_vexpand(True)
        scroller.set_child(self.detail_view)
        card_box.append(scroller)

        root.append(card)
        self.set_content(root)

    def _refresh_content(self) -> None:
        url = self.controller.url
        self.url_entry.set_text(url)
        self._set_qr_from_url(url)
        self._write_detail(
            f"Session token refreshed.\nURL: {url}\nToken length: {len(self.controller.state.token)}"
        )
        self._set_status(self.controller.state.last_message, self.controller.state.last_error)

    def _set_qr_from_url(self, url: str) -> None:
        qr = qrcode.QRCode(error_correction=qrcode.constants.ERROR_CORRECT_M, box_size=10, border=3)
        qr.add_data(url)
        qr.make(fit=True)
        img = qr.make_image(fill_color="black", back_color="white").convert("RGB")
        img = img.resize((360, 360), Image.Resampling.NEAREST)

        import io

        bio = io.BytesIO()
        img.save(bio, format="PNG")
        loader = GdkPixbuf.PixbufLoader.new_with_type("png")
        loader.write(bio.getvalue())
        loader.close()
        pixbuf = loader.get_pixbuf()
        if pixbuf is None:
            raise RuntimeError("Could not create QR image")
        self._qr_texture = Gdk.Texture.new_for_pixbuf(pixbuf)
        self.qr_picture.set_paintable(self._qr_texture)

    def _set_status(self, message: str, error: str = "") -> None:
        self.status_label.set_label(message)
        if error:
            self.status_label.add_css_class("error")
        else:
            self.status_label.remove_css_class("error")

    def _write_detail(self, text: str) -> None:
        self.detail_buffer.set_text(text + "\n")

    def copy_url(self, *_args) -> None:
        display = Gdk.Display.get_default()
        if display is None:
            self._write_detail("No display available to access clipboard.")
            return
        clipboard = display.get_clipboard()
        clipboard.set_text(self.url_entry.get_text())
        self._write_detail("URL copied to clipboard.")

    def open_phone_page(self, *_args) -> None:
        url = self.url_entry.get_text()
        try:
            Gio.AppInfo.launch_default_for_uri(url, None)
            self._write_detail("Opened the phone page in the default browser.")
        except Exception as exc:
            self._write_detail(f"Could not open browser: {exc}")

    def on_refresh_session(self, *_args) -> None:
        if self.controller.state.unlocked:
            self._write_detail("The current session is already unlocked.")
            return
        try:
            self.controller.refresh_session()
        except Exception as exc:
            self._write_detail(str(exc))
            return
        self._refresh_content()

    def _poll_state(self) -> bool:
        state = self.controller.state
        self._set_status(state.last_message, state.last_error)
        return True

    def _on_quit_clicked(self, *_args) -> None:
        self.close()

    def _on_close_request(self, *_args) -> bool:
        self.controller.stop()
        return False


class DesktopUnlockApplication(Adw.Application):
    def __init__(self, bind_host: str, unlock_command: list[str]):
        super().__init__(application_id="com.example.DesktopQRUnlock", flags=Gio.ApplicationFlags.FLAGS_NONE)
        self.bind_host = bind_host
        self.unlock_command = unlock_command
        self.controller = DesktopUnlockController(bind_host=bind_host, unlock_command=unlock_command)
        self.window: Optional[DesktopUnlockWindow] = None

    def do_activate(self) -> None:
        if self.window is None:
            self.controller.start()
            self.window = DesktopUnlockWindow(self, self.controller)
        self.window.present()

    def do_shutdown(self) -> None:
        self.controller.stop()
        super().do_shutdown()


def parse_unlock_command() -> list[str]:
    raw = os.environ.get("UNLOCK_COMMAND", "").strip()
    if raw:
        return shlex.split(raw)

    session_id = os.environ.get("XDG_SESSION_ID", "").strip()
    if session_id:
        return ["loginctl", "unlock-session", session_id]

    return []


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="QR-based desktop unlock companion")
    parser.add_argument("--bind-host", default=DEFAULT_BIND_HOST, help="Host to bind the local web server to")
    return parser.parse_args(argv)


def main(argv: list[str]) -> int:
    # argv should not include the script name; pass only user-supplied args.
    args = parse_args(argv)
    app = DesktopUnlockApplication(bind_host=args.bind_host, unlock_command=parse_unlock_command())
    return app.run(sys.argv)


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
