# Desktop QR Unlock (GTK4 / Libadwaita)

A small desktop companion app for a user-owned Linux desktop.

What it does:

- Starts a tiny local web server on the desktop.
- Shows a QR code that points to the phone page.
- The phone page has a single **Unlock desktop** button.
- Pressing the button sends a one-time unlock signal back to the desktop.

## Requirements

- Python 3.11 or newer
- `uv`
- GTK 4
- Libadwaita
- PyGObject (`gi`)
- `qrcode`
- `Pillow`

`uv` installs the Python packages from `pyproject.toml`.
GTK and PyGObject still come from your Linux distribution.
The bundled launcher creates a virtual environment with access to the system site-packages directory so the `gi` bindings can be seen at runtime.

## Run with uv

From the project folder:

```bash
./run.sh
```

Or run it manually after creating the project environment with system site-packages:

```bash
uv venv --system-site-packages
uv run python app.py
```

## Optional unlock command

Set `UNLOCK_COMMAND` to the command you want to run when the unlock signal is accepted.

Example:

```bash
export UNLOCK_COMMAND='loginctl unlock-session "$XDG_SESSION_ID"'
./run.sh
```

If `UNLOCK_COMMAND` is not set, the app still accepts the signal and changes its own state, but it does not call any system unlock command.

## Notes

- The QR contains a one-time token.
- The unlock endpoint accepts that token only once.
- The app binds to `0.0.0.0` by default so a phone on the same network can reach it.
