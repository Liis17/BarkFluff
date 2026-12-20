"""Refresh the agent pinned in backend and Builder builds. Run before publishing images."""
import hashlib
import json
import re
from pathlib import Path
from urllib.request import urlopen

root = Path(__file__).resolve().parents[2]
agent = root / "Docker/Lognara/agent"
builder = root / "Tools/BarkFluff.Builder/ComposeGenerator.cs"
with urlopen("https://api.github.com/repos/Liis17/Lognara/releases?per_page=100", timeout=30) as response:
    release = max(
        (item for item in json.load(response)
         if not item["draft"] and not item["prerelease"]
         and re.fullmatch(r"agent-[0-9]{8}-[0-9]{6}-[a-f0-9]+", item["tag_name"])),
        key=lambda item: item["published_at"],
    )
tag = release["tag_name"]
checksums = []
values = {"LognaraAgentRelease": tag}
for arch in ("amd64", "arm64"):
    archive = f"lognara-agent-linux-{arch}.tar.gz"
    asset = next(item for item in release["assets"] if item["name"] == archive)
    with urlopen(f"https://github.com/Liis17/Lognara/releases/download/{tag}/{archive}", timeout=60) as response:
        digest = hashlib.sha256()
        for block in iter(lambda: response.read(1024 * 1024), b""):
            digest.update(block)
    if asset["digest"] != "sha256:" + digest.hexdigest():
        raise ValueError(f"Checksum mismatch for {archive}")
    checksums.append(f"{digest.hexdigest()}  {archive}\n")
    values[f"Lognara{arch.capitalize()}Sha256"] = digest.hexdigest()


def replace_one(source, pattern, replacement):
    result, count = re.subn(pattern, replacement, source, flags=re.MULTILINE)
    if count != 1:
        raise ValueError(f"Expected exactly one match for {pattern}")
    return result


installer = agent / "install-agent.sh"
script = replace_one(installer.read_text(), "^release='[^']+'$", f"release='{tag}'")
code = builder.read_text()
for name, value in values.items():
    code = replace_one(code, f'{name} = "[^"]+";', f'{name} = "{value}";')
installer.write_bytes(script.encode())
(agent / "SHA256SUMS").write_bytes("".join(checksums).encode())
builder.write_bytes(code.encode())
print(f"Verified {tag} for amd64 and arm64")
