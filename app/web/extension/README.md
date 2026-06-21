# LuminaFlex Chrome extension

One-click remote desktop from the Chrome toolbar — similar to Chrome Remote Desktop.

## Install (unpacked, ~30 seconds)

1. Generate icons once (from repo root):

   ```bash
   python3 scripts/generate-web-icons.py
   ```

2. Open Chrome → **Extensions** → enable **Developer mode**.

3. Click **Load unpacked** and select this folder:

   ```
   app/web/extension
   ```

4. Pin **LuminaFlex Remote** to the toolbar.

## Use

1. On the computer you want to control, install Lumina and turn on **Share this computer** (or use your organization's hosted relay).

2. Click the LuminaFlex icon → enter computer name/IP → **Connect**.

   The extension opens the web viewer and connects automatically.

3. Optional: expand **Settings** to change the viewer URL (default `http://127.0.0.1:8080`).

## PWA (no extension)

From the web viewer, use Chrome’s **Install app** button (or menu → **Install LuminaFlex**) to add a home-screen / app shortcut with the same one-click connect flow.