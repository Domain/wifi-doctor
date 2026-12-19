#!/usr/bin/env python3
"""生成 version.json（App 自动更新清单）与 GitHub Release 说明。

用法：
    python3 scripts/update_manifest.py <apk_path> [--repo owner/name] [--release-notes <file>] [--notes <text>]

- 版本号从 app/build.gradle.kts 的 versionCode / versionName 读取；
- notes 默认沿用现有 version.json 里的 notes（发版前先改 notes 再构建）；
- apkUrls 依次为 GitHub Release 直链 + raw / jsDelivr 镜像，App 会按顺序重试。
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def read_version():
    path = os.path.join(ROOT, "app", "build.gradle.kts")
    with open(path, encoding="utf-8") as f:
        text = f.read()
    m_code = re.search(r"versionCode\s*=\s*(\d+)", text)
    m_name = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    if not m_code or not m_name:
        raise SystemExit("无法从 app/build.gradle.kts 读取 versionCode / versionName")
    return int(m_code.group(1)), m_name.group(1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("apk", help="要发布的 APK 路径")
    ap.add_argument("--repo", default=None, help="GitHub 仓库 owner/name，默认取 GITHUB_REPOSITORY 或 Domain/wifi-doctor")
    ap.add_argument("--release-notes", default=None, help="同时写出 GitHub Release 正文到该文件")
    ap.add_argument("--notes", default=None, help="覆盖 version.json 里的更新说明")
    args = ap.parse_args()

    repo = args.repo or os.environ.get("GITHUB_REPOSITORY") or "Domain/wifi-doctor"
    vc, vn = read_version()

    manifest_path = os.path.join(ROOT, "version.json")
    data = {}
    if os.path.exists(manifest_path):
        try:
            with open(manifest_path, encoding="utf-8") as f:
                data = json.load(f)
        except Exception:
            data = {}

    apk_path = args.apk if os.path.isabs(args.apk) else os.path.join(ROOT, args.apk)
    if not os.path.exists(apk_path):
        raise SystemExit(f"找不到 APK：{apk_path}")
    size = os.path.getsize(apk_path)
    sha = hashlib.sha256(open(apk_path, "rb").read()).hexdigest()
    notes = args.notes if args.notes is not None else data.get("notes", "")

    data.update({
        "versionCode": vc,
        "versionName": vn,
        "publishedAt": datetime.date.today().isoformat(),
        "notes": notes,
        "sha256": sha,
        "size": size,
        "apkUrls": [
            f"https://github.com/{repo}/releases/download/v{vn}/wifi-doctor-{vn}.apk",
            f"https://raw.githubusercontent.com/{repo}/main/wifi-doctor.apk",
            f"https://cdn.jsdelivr.net/gh/{repo}@main/wifi-doctor.apk",
            f"https://fastly.jsdelivr.net/gh/{repo}@main/wifi-doctor.apk",
            f"https://gcore.jsdelivr.net/gh/{repo}@main/wifi-doctor.apk",
        ],
        "pageUrl": f"https://github.com/{repo}/releases",
    })
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print(f"version.json -> v{vn} (versionCode {vc}), {size} bytes, sha256={sha[:12]}...")

    if args.release_notes:
        body = (notes or "").strip() or f"WiFi 医生 {vn}"
        body += (
            "\n\n---\n\n"
            f"**版本**：{vn}（versionCode {vc}）  \n"
            f"**安装包**：`wifi-doctor-{vn}.apk`（{size / 1024:.0f} KB）  \n"
            f"**SHA-256**：`{sha}`\n\n"
            f"<!-- wd:versionCode={vc} -->\n"
        )
        with open(args.release_notes, "w", encoding="utf-8") as f:
            f.write(body)
        print(f"release notes -> {args.release_notes}")


if __name__ == "__main__":
    main()
