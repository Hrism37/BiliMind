#!/usr/bin/env python3
"""用 GitHub Git Data API 推送本地提交到远端。

为什么需要它：这台机器到 github.com:443 的 git 传输经常超时
（`git push` 卡死 130s+ 后报 "Failed to connect to github.com port 443"），
但 api.github.com 走 HTTPS 是通的（实测 200，0.34s）。所以改用 REST API 建 tree/commit/ref。

用法：
    tools/push.py                # 推送 HEAD
    tools/push.py <commit-ish>   # 推送指定提交
    tools/push.py --dry-run      # 只打印计划，不改远端

只上传与远端 main 有差异的文件，未改动文件复用已有 blob sha，不重传内容。
路径用 git 的 -z 输出（NUL 分隔），避免中文路径被加引号、空格路径被拆开。
"""
from __future__ import annotations

import base64
import json
import subprocess
import sys

REPO = "Hrism37/BiliMind"
BRANCH = "main"
# git fetch 到 github.com 也会超时，所以把上次推送成功后的远端 sha 记在本地，
# 用它判断"本地是否还有未推送的改动"，而不是依赖 origin/main 引用。
BASE_FILE = ".git/remote-base-sha"


def sh(*args: str, check: bool = True) -> str:
    p = subprocess.run(args, capture_output=True, text=True)
    if check and p.returncode != 0:
        raise SystemExit(f"命令失败: {' '.join(args)}\n{p.stderr}")
    return p.stdout


def read_base() -> str:
    try:
        with open(BASE_FILE, "r", encoding="utf-8") as f:
            return f.read().strip()
    except FileNotFoundError:
        return ""


def write_base(sha: str) -> None:
    with open(BASE_FILE, "w", encoding="utf-8") as f:
        f.write(sha)


def gh(*args: str, input_data: str | None = None, check: bool = True) -> str:
    p = subprocess.run(
        ["gh", *args],
        capture_output=True,
        text=True,
        input=input_data,
    )
    if check and p.returncode != 0:
        raise SystemExit(f"gh 失败: {' '.join(args)}\n{p.stderr}")
    return p.stdout


def remote_blobs(sha: str) -> dict[str, str]:
    """远端树里所有 blob 的 path -> sha。"""
    out = gh(
        "api",
        f"repos/{REPO}/git/trees/{sha}?recursive=1",
        "--jq",
        '.tree[] | select(.type=="blob") | [.path, .sha] | @tsv',
    )
    result: dict[str, str] = {}
    for line in out.splitlines():
        if "\t" in line:
            path, blob = line.split("\t", 1)
            result[path] = blob
    return result


def local_tree(sha: str) -> list[tuple[str, str, str]]:
    """本地树的 (mode, blob_sha, path) 列表，含子模块等所有条目。"""
    # -z: NUL 分隔且不做路径转义；每条形如 "<mode> <type> <sha>\t<path>"
    raw = sh("git", "ls-tree", "-r", "-z", sha)
    entries: list[tuple[str, str, str]] = []
    for chunk in raw.split("\0"):
        if not chunk.strip():
            continue
        meta, _, path = chunk.partition("\t")
        parts = meta.split()
        if len(parts) != 3:
            continue
        entries.append((parts[0], parts[2], path))
    return entries


def git_show_b64(sha: str, path: str) -> str:
    p = subprocess.run(
        ["git", "show", f"{sha}:{path}"],
        capture_output=True,
    )
    if p.returncode != 0:
        raise SystemExit(f"读取 {path} 失败: {p.stderr.decode('utf-8', 'replace')}")
    return base64.b64encode(p.stdout).decode("ascii")


def main() -> int:
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    dry_run = "--dry-run" in sys.argv[1:]
    ref = args[0] if args else "HEAD"

    local_sha = sh("git", "rev-parse", ref).strip()
    remote_sha = gh("api", f"repos/{REPO}/git/ref/heads/{BRANCH}", "--jq", ".object.sha").strip()

    if local_sha == remote_sha:
        print(f"远端已是 {local_sha[:7]}，无需推送")
        return 0

    print(f"远端 {remote_sha[:7]} -> 本地 {local_sha[:7]}")

    have = remote_blobs(remote_sha)
    tree_items: list[dict] = []
    uploaded = reused = 0

    for mode, blob, path in local_tree(local_sha):
        if have.get(path) == blob:
            tree_items.append({"path": path, "mode": mode, "type": "blob", "sha": blob})
            reused += 1
            continue
        if dry_run:
            print(f"  [would upload] {path}")
            uploaded += 1
            tree_items.append({"path": path, "mode": mode, "type": "blob", "sha": blob})
            continue
        # 通过 stdin 传 JSON：单文件 base64 超过 128KB（Linux 单个参数上限）时，
        # 用 `-f content=...` 会触发 OSError: [Errno 7] Argument list too long。
        blob_payload = json.dumps(
            {"content": git_show_b64(local_sha, path), "encoding": "base64"}
        )
        new_sha = gh(
            "api",
            "-X",
            "POST",
            f"repos/{REPO}/git/blobs",
            "--input",
            "-",
            "--jq",
            ".sha",
            input_data=blob_payload,
        ).strip()
        tree_items.append({"path": path, "mode": mode, "type": "blob", "sha": new_sha})
        uploaded += 1

    print(f"上传 {uploaded} 个文件，复用 {reused} 个")

    if dry_run:
        print("dry-run，未改动远端")
        return 0

    payload = json.dumps({"tree": tree_items})
    new_tree = gh(
        "api", "-X", "POST", f"repos/{REPO}/git/trees", "--input", "-", "--jq", ".sha", input_data=payload
    ).strip()
    print(f"新树 {new_tree[:7]}")

    msg = sh("git", "log", "-1", "--format=%B", local_sha)
    new_commit = gh(
        "api",
        "-X",
        "POST",
        f"repos/{REPO}/git/commits",
        "--input",
        "-",
        "--jq",
        ".sha",
        input_data=json.dumps(
            {"message": msg, "tree": new_tree, "parents": [remote_sha]}
        ),
    ).strip()
    print(f"新提交 {new_commit[:7]}")

    gh(
        "api",
        "-X",
        "PATCH",
        f"repos/{REPO}/git/refs/heads/{BRANCH}",
        "--input",
        "-",
        "--jq",
        ".object.sha",
        input_data=json.dumps({"sha": new_commit, "force": False}),
    )
    print(f"已推送 {BRANCH} -> {new_commit[:7]}")

    # 记下远端真实 sha。不能用 git fetch/reset 对齐：github.com 的 git 传输在这台机器上
    # 经常超时（GnuTLS recv error），reset --soft 到 origin/main 会失败。
    # 内容已经通过 API 保证一致，只是本地 commit 对象的 sha 与远端不同，这不影响后续推送。
    write_base(new_commit)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
