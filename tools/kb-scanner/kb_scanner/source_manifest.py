"""固定本次扫描的原始字节身份，不追踪项目树之外的依赖。"""
from hashlib import sha256
from pathlib import Path
import unicodedata


class SourceManifest:
    def __init__(self, root, paths):
        self.root = Path(root).resolve()
        self.entries = {}
        self.names = set()
        for name in paths:
            self.include(name)

    def path(self, name):
        if (not name or "\\" in name or "\0" in name or ":" in name.split("/")[0]
                or any(p in ("", ".", "..") for p in name.split("/"))):
            raise ValueError("unsafe source path")
        path = self.root / name
        if path.resolve(strict=True) != path or not path.is_file():
            raise ValueError("source outside fixed tree or symbolic link")
        return path

    def _identity(self, name):
        digest, size = sha256(), 0
        with self.path(name).open("rb") as stream:
            while block := stream.read(65536):
                digest.update(block)
                size += len(block)
        return digest.hexdigest(), size

    def include(self, name):
        if name not in self.entries:
            key = unicodedata.normalize("NFC", name)
            if key in self.names:
                raise ValueError("ambiguous source path")
            self.entries[name] = self._identity(name)
            self.names.add(key)

    def read(self, path):
        name = path.relative_to(self.root).as_posix()
        self.include(name)
        data = self.path(name).read_bytes()
        if (sha256(data).hexdigest(), len(data)) != self.entries[name]:
            raise ValueError("source changed during projection")
        return data.decode("utf-8")

    def rows(self):
        for name in sorted(self.entries):
            digest, size = self.entries[name]
            yield {"file": name, "sha256": digest, "bytes": size}

    def verify(self):
        result = sha256()
        for row in self.rows():
            name = row["file"]
            if self._identity(name) != self.entries[name]:
                raise ValueError("source changed during scan")
            result.update(f"{name}\0{row['sha256']}\0{row['bytes']}\n".encode())
        return result.hexdigest()
