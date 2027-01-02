#!/usr/bin/env python3
"""把完整 rootfs 里用不到的 Codex CLI 二进制单独打成可选外置扩展包。

用法：
  python3 tools/pack_codex_cli.py <完整 rootfs.gztar> <输出 codex-cli-ext.zip>

扩展包不集成进 APK，放到手机
  /sdcard/Android/data/ru.queuejw.lumetro/files/codex-cli-ext.zip
或在「CodexWeb 控制台设置 → 可选 Codex CLI 扩展包」里选包导入，重启后生效。
"""
import hashlib
import json
import os
import sys
import tarfile
import zipfile

WANT = {
    "./opt/codex/codex": "opt/codex/codex",
    "./opt/codex/codex-code-mode-host": "opt/codex/codex-code-mode-host",
}


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    src, out = sys.argv[1], sys.argv[2]
    manifest = {"format": "codex-cli-ext", "version": 1, "files": {}, "sizes": {}}
    with tarfile.open(src, "r:gz") as tin, zipfile.ZipFile(
        out, "w", zipfile.ZIP_DEFLATED, compresslevel=6
    ) as zout:
        for m in tin:
            if m.name not in WANT:
                continue
            name = WANT[m.name]
            f = tin.extractfile(m)
            if f is None:
                raise RuntimeError("不是普通文件: " + m.name)
            md5 = hashlib.md5()
            size = 0
            zi = zipfile.ZipInfo(name)
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.external_attr = (m.mode & 0xFFFF) << 16
            with zout.open(zi, "w") as dst:
                while True:
                    b = f.read(1 << 20)
                    if not b:
                        break
                    md5.update(b)
                    size += len(b)
                    dst.write(b)
            manifest["files"][name] = md5.hexdigest()
            manifest["sizes"][name] = size
            print(f"  {name}: {size / 1048576:.2f} MB md5={md5.hexdigest()}")
        if len(manifest["files"]) != len(WANT):
            raise RuntimeError("完整 rootfs 中缺少 Codex CLI 二进制")
        zout.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2))
    print(f"-> {out} ({os.path.getsize(out) / 1048576:.2f} MB)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
