#!/usr/bin/env python3
"""提取编译产物目录中所有 .class 的字节码常量池（Class 引用 + URL/危险字符串字面量），供 pr_gate.py 对比。"""

from __future__ import annotations

import json
import pathlib
import re
import shutil
import subprocess
import sys

CLASS_REF_RE = re.compile(r"=\s+Class\s+#\d+\s+//\s+(.+)$")
UTF8_RE = re.compile(r"=\s+Utf8\s+(.*)$")
URL_RE = re.compile(r"https?://[^\s\"'<>\\]+", re.IGNORECASE)
IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")
REFLECT_CLASS_RE = re.compile(
    r"^(?:java\.net\.|javax\.net\.|dalvik\.system\.|android\.webkit\.|java\.lang\.Runtime|java\.lang\.ProcessBuilder)[A-Za-z0-9_.$]+$"
)


def resolve_javap() -> str:
    java_home = pathlib.Path(
        subprocess.run(
            ["bash", "-lc", 'echo "${JAVA_HOME:-}"'],
            capture_output=True,
            text=True,
            check=False,
        ).stdout.strip()
    )
    if java_home and (java_home / "bin/javap").is_file():
        return str(java_home / "bin/javap")
    found = shutil.which("javap")
    if not found:
        raise RuntimeError("javap not found")
    return found


def main() -> int:
    if len(sys.argv) != 3:
        sys.stderr.write(f"Usage: {sys.argv[0]} <classes_dir> <out_json>\n")
        return 2

    cls_dir = pathlib.Path(sys.argv[1]).resolve()
    out_path = pathlib.Path(sys.argv[2]).resolve()
    javap = resolve_javap()

    class_files = sorted(str(p) for p in cls_dir.rglob("*.class"))
    if not class_files:
        raise RuntimeError(f"No .class files found under {cls_dir}")

    classes: set[str] = set()
    urls: set[str] = set()
    ips: set[str] = set()
    reflect_targets: set[str] = set()

    # 分批调用 javap -v 解析常量池
    batch_size = 32
    for i in range(0, len(class_files), batch_size):
        chunk = class_files[i : i + batch_size]
        res = subprocess.run(
            [javap, "-v", "-p", *chunk],
            capture_output=True,
            text=True,
            errors="replace",
            check=False,
        )
        if res.returncode != 0:
            raise RuntimeError(f"javap failed: {res.stderr[:400]}")
        for raw in res.stdout.splitlines():
            line = raw.strip()
            mc = CLASS_REF_RE.search(line)
            if mc:
                cname = mc.group(1).strip().strip('"')
                classes.add(cname)
                continue
            mu = UTF8_RE.search(line)
            if mu:
                val = mu.group(1).strip()
                for u in URL_RE.findall(val):
                    urls.add(u.rstrip(".,;)"))
                for ip in IPV4_RE.findall(val):
                    # 排除常见版本号形如 5.1.0.0 或 127.0.0.1 之外的可疑公网 IP
                    octets = [int(x) for x in ip.split(".")]
                    if all(0 <= o <= 255 for o in octets) and octets[0] >= 10:
                        ips.add(ip)
                if REFLECT_CLASS_RE.match(val):
                    reflect_targets.add(val)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(
        json.dumps(
            {
                "class_count": len(class_files),
                "classes": sorted(classes),
                "urls": sorted(urls),
                "ips": sorted(ips),
                "reflect_targets": sorted(reflect_targets),
            },
            ensure_ascii=False,
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    print(f"Extracted constant pool from {len(class_files)} .class files -> {out_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
