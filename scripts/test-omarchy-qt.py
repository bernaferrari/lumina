#!/usr/bin/env python3
"""Offscreen checks against unpacked Omarchy tags. See omarchy/README.md."""
import os
from pathlib import Path
import runpy
import sys

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
os.environ.setdefault("QT_QUICK_BACKEND", "software")

from PIL import Image
from PySide6.QtCore import QUrl, Qt
from PySide6.QtGui import QGuiApplication, QImage
from PySide6.QtQuick import QQuickView
from PySide6.QtTest import QTest
import qrcode
import zxingcpp

ROOT = Path(__file__).resolve().parents[1] / "omarchy"


def check_shell(tag):
    editor = runpy.run_path(str(ROOT / "edit-menu.py"))
    block = (ROOT / "bin/lumina-omarchy").read_text().split("cat <<'JSONC'\n")[1].split("\nJSONC")[0]
    original = (tag / "config/omarchy/extensions/omarchy-menu.jsonc").read_text()
    merged = editor["candidate"](original, block)
    parse = editor["parse"]
    assert parse(editor["candidate"](merged))[0] == parse(original)[0]
    defaults = parse((tag / "default/omarchy/omarchy-menu.jsonc").read_text())[0]
    managed = parse("{\n" + block + "\n}")[0]
    for key in managed:
        parent = key.rpartition(".")[0]
        assert parent in defaults or parent in managed, key
        assert key not in defaults, key
    assert "function rescanPlugins(" in (tag / "shell/shell.qml").read_text()
    assert "--before" in (tag / "bin/omarchy-bar").read_text()

    # The widget must use shell controls, including their cursor rings,
    # mirroring and theme settings, on every supported tag.
    panel = (ROOT / "plugin/Panel.qml").read_text()
    for name in ["ToggleSwitch", "Button", "PanelHero", "PanelKeyCatcher"]:
        assert (tag / "shell/Ui" / f"{name}.qml").is_file(), name
        assert f"{name} {{" in panel or f": Ui.{name} {{" in panel, name
    assert "iconSize: button.iconSize" in panel
    assert "focusTarget: panel.loadedContent" in panel

    view = QQuickView()
    view.setSource(QUrl.fromLocalFile(str(tag / "shell/Ui/PanelKeyCatcher.qml")))
    assert view.status() == QQuickView.Ready, view.errors()
    catcher = view.rootObject()
    events = []
    catcher.moveRequested.connect(lambda x, y: events.append((x, y)))
    catcher.textKey.connect(lambda text, *_: events.append(text))
    catcher.activateRequested.connect(lambda *_: events.append("enter"))
    view.show()
    catcher.forceActiveFocus()
    for key in [Qt.Key_J, Qt.Key_K, Qt.Key_H, Qt.Key_L, Qt.Key_Y, Qt.Key_Return]:
        QTest.keyClick(view, key)
    assert events == [(0, 1), (0, -1), (-1, 0), (1, 0), "y", "enter"], events
    view.close()
    print(tag.name, "menu, shell entry points and keyboard passed")


def check_pairing():
    view = QQuickView()
    view.setInitialProperties({"rows": []})
    view.setSource(QUrl.fromLocalFile(str(ROOT / "plugin/PairingCode.qml")))
    assert view.status() == QQuickView.Ready, view.errors()
    view.setResizeMode(QQuickView.SizeRootObjectToView)
    view.resize(248, 248)
    view.show()
    for length in [80, 420, 780, 112, 0]:
        link = "lumina://pair?token=" + "x" * length
        code = qrcode.QRCode(error_correction=qrcode.constants.ERROR_CORRECT_L, border=4)
        code.add_data(link)
        rows = ["".join("1" if bit else "0" for bit in row) for row in code.get_matrix()] if length else []
        view.rootObject().setProperty("rows", rows)
        QTest.qWait(180)
        image = view.grabWindow().convertToFormat(QImage.Format_RGBA8888)
        pixels = Image.frombytes("RGBA", (image.width(), image.height()), bytes(image.constBits()))
        result = zxingcpp.read_barcode(pixels.convert("RGB"))
        if length:
            assert result and result.text == link, length
        else:
            assert result is None, "stale invitation after clearing"
    view.close()
    print("Pairing QR rendering, renewal and clearing passed")


if __name__ == "__main__":
    app = QGuiApplication([])
    for directory in sys.argv[1:]:
        check_shell(Path(directory).resolve())
    check_pairing()
