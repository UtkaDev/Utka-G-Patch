"""Prepare a systemless sysconfig overlay for ColorOS with Google's bundled JAR."""

import argparse
from pathlib import Path
import xml.etree.ElementTree as ET


LIBRARY = "com.google.android.dialer.support"
FEATURE = "com.google.android.apps.dialer.SUPPORTED"


def prepare(source: Path, output: Path) -> None:
    original = source.read_bytes()
    config = ET.fromstring(original)
    if config.tag not in {"permissions", "config"}:
        raise ValueError("Expected a ColorOS sysconfig document.")

    if any(node.get("name") in {LIBRARY, FEATURE} for node in config):
        raise ValueError("The source already contains Google Phone support metadata.")

    closing_tag = f"</{config.tag}>".encode()
    if original.count(closing_tag) != 1:
        raise ValueError("Expected one closing tag for the sysconfig root.")

    support = (
        f'    <library name="{LIBRARY}" file="/product/framework/{LIBRARY}.jar" />\n'
        f'    <feature name="{FEATURE}" />\n'
    ).encode()
    modified = original.replace(closing_tag, support + closing_tag, 1)
    ET.fromstring(modified)
    # Rebuild from the current firmware at boot. Never mount a previous OTA's XML.
    script = Path(__file__).with_name("utka-phone-support.sh").read_text(encoding="utf-8")
    output.mkdir(parents=True, exist_ok=True)
    (output / "google.xml").write_bytes(modified)
    (output / "utka-phone-support.sh").write_text(script, encoding="utf-8", newline="\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Unmodified /product/etc/sysconfig/google.xml")
    parser.add_argument("output", type=Path, help="Directory for the generated XML and boot script")
    args = parser.parse_args()
    prepare(args.source, args.output)
