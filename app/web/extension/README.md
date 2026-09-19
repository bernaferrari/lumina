# LuminaFlex Chrome extension

One-click remote desktop from the Chrome toolbar — similar to Chrome Remote Desktop.

The checked-in contract is documented in
[`docs/REPOSITORY_MAP.md`](../../../docs/REPOSITORY_MAP.md#chrome-extension-contract).
This directory is an unpacked Manifest V3 development source tree, not a
published or signed Chrome Web Store extension.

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

2. Click the LuminaFlex icon. On first use, enter the **Viewer URL** supplied by your administrator, then the **Computer address or code** → **Open viewer**.

   The extension opens the web viewer and connects automatically.

3. Expand **Viewer setup** to change the viewer URL later. There is no default viewer deployment; opening the extension does not configure a host or gateway.

The popup stores only `host` and `viewerUrl` in `chrome.storage.sync` and opens
the configured viewer with `?host=<host>&connect=1`. The viewer must therefore
serve `app/web` at the configured base URL. `background.js` declares the same
connect message contract, but the popup currently opens its tab directly.

## PWA (no extension)

From the web viewer, use Chrome’s **Install app** button (or menu → **Install LuminaFlex**) to add a home-screen / app shortcut with the same one-click connect flow.
