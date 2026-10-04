#!/usr/bin/env python3
"""Validate invitation packaging resources and jpackage arguments, not OS installs."""

import importlib.util
import json
from pathlib import Path
import stat
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile


ROOT = Path(__file__).resolve().parent.parent
SPEC = importlib.util.spec_from_file_location("invitation_packager", ROOT / "scripts/package-desktop-invitations.py")
PACKAGER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PACKAGER)
NS = {"w": "http://schemas.microsoft.com/wix/2006/wi"}


class InvitationPackagingTest(unittest.TestCase):
    def test_linux_keeps_jdk_fields_and_passes_one_uri(self):
        original = "[Desktop Entry]\nName=APPLICATION_NAME\nComment=APPLICATION_DESCRIPTION\nExec=APPLICATION_LAUNCHER\nIcon=APPLICATION_ICON\nTerminal=false\nType=Application\nCategories=DEPLOY_BUNDLE_CATEGORY\nDESKTOP_MIMES\n"
        result = PACKAGER.linux_desktop(original)
        self.assertIn("Exec=APPLICATION_LAUNCHER %u\n", result)
        self.assertIn("MimeType=x-scheme-handler/lumina;\n", result)
        self.assertEqual(original.replace("Exec=APPLICATION_LAUNCHER", "Exec=APPLICATION_LAUNCHER %u").replace("DESKTOP_MIMES", "MimeType=x-scheme-handler/lumina;"), result)
        self.assertNotIn("xdg-mime", result)

    def test_changed_templates_fail_before_shipping_an_unregistered_installer(self):
        with self.assertRaises(ValueError):
            PACKAGER.linux_desktop("[Desktop Entry]\nExec=changed\n")
        with self.assertRaises(ValueError):
            PACKAGER.windows_installer("<Wix><Product/></Wix>", "")

    def test_windows_authors_and_removes_only_lumina_owned_values(self):
        template = '<Wix xmlns="http://schemas.microsoft.com/wix/2006/wi"><Product><Feature Id="DefaultFeature"><ComponentGroupRef Id="FileAssociations"/></Feature></Product></Wix>'
        fragment = (ROOT / "app/desktop/distribution/windows-invitation.xml").read_text()
        result = ET.fromstring(PACKAGER.windows_installer(template, fragment))
        component = result.find(".//w:Component", NS)
        self.assertEqual("LuminaInvitationCapabilities", component.get("Id"))
        self.assertEqual("6F0BA9CA-9A96-4C83-9E09-11646BE38292", component.get("Guid"))
        reference = result.find(".//w:ComponentRef", NS)
        self.assertEqual(component.get("Id"), reference.get("Id"))
        values = result.findall(".//w:RegistryValue", NS)
        self.assertTrue(values)
        for value in values:
            self.assertEqual("HKCU", value.get("Root"))
            key = value.get("Key")
            self.assertTrue(key.startswith("Software\\Classes\\Lumina.Invitation") or key.startswith("Software\\Lumina\\Capabilities") or (key == "Software\\RegisteredApplications" and value.get("Name") == "Lumina"))
            self.assertNotIn("UserChoice", key)
            self.assertFalse(key.startswith("Software\\Classes\\lumina"))
        command = next(v for v in values if v.get("Key").endswith("shell\\open\\command"))
        self.assertEqual('"[INSTALLDIR]Lumina.exe" "%1"', command.get("Value"))
        association = next(v for v in values if v.get("Key").endswith("URLAssociations"))
        self.assertEqual(("lumina", "Lumina.Invitation"), (association.get("Name"), association.get("Value")))

    def test_linux_packages_compose_image_using_current_jdk_override(self):
        with tempfile.TemporaryDirectory(prefix="lumina-invitation-package-") as folder:
            root = Path(folder)
            jdk = root / "jdk"
            (jdk / "bin").mkdir(parents=True)
            (jdk / "jmods").mkdir()
            (jdk / "release").write_text('JAVA_VERSION="21.0.11"\n')
            log = root / "arguments.json"
            executable = jdk / "bin/jpackage"
            executable.write_text('''#!/usr/bin/env python3
import json, sys
from pathlib import Path
args=sys.argv[1:]
resource=Path(args[args.index("--resource-dir")+1]) / "Lumina.desktop"
assert "MimeType=x-scheme-handler/lumina;" in resource.read_text()
Path(''' + repr(str(log)) + ''').write_text(json.dumps(args))
''')
            executable.chmod(stat.S_IRUSR | stat.S_IWUSR | stat.S_IXUSR)
            with zipfile.ZipFile(jdk / "jmods/jdk.jpackage.jmod", "w") as module:
                module.writestr("classes/jdk/jpackage/internal/resources/template.desktop", "[Desktop Entry]\nExec=APPLICATION_LAUNCHER\nDESKTOP_MIMES\n")
            image = root / "Lumina"
            (image / "bin").mkdir(parents=True)
            (image / "bin/Lumina").write_text("fixture launcher")
            destination = root / "output"
            PACKAGER.package("linux", image, destination, "0.1.0", jdk)
            arguments = json.loads(log.read_text())
            self.assertEqual("deb", arguments[arguments.index("--type") + 1])
            self.assertEqual(str(image.resolve()), arguments[arguments.index("--app-image") + 1])
            self.assertIn("--linux-shortcut", arguments)
            self.assertNotIn("--file-associations", arguments)
            self.assertFalse(Path(arguments[arguments.index("--resource-dir") + 1]).exists())


if __name__ == "__main__":
    unittest.main()
