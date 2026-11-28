from __future__ import annotations

import difflib
import os
import shlex
import stat
import subprocess
from pathlib import Path

MAX_DIFF_CHARS = 40_000
MAX_UNTRACKED_FILE_BYTES = 1_000_000
MAX_SNAPSHOT_FILE_BYTES = 512_000
MAX_SNAPSHOT_TOTAL_BYTES = 8_000_000
MAX_SNAPSHOT_FILES = 2_000
SKIP_SNAPSHOT_DIRS = {
    ".git", ".freenerf", ".venv", "venv", "node_modules", "__pycache__",
    ".pytest_cache", ".mypy_cache", "target", "build", ".gradle",
}


READ_ONLY = {
    "status", "diff", "log", "show", "branch", "rev-parse",
    "ls-files", "blame", "describe", "remote", "stash", "tag",
}
ALLOWED = READ_ONLY | {"add", "commit", "checkout", "restore", "config"}
FORBIDDEN = {
    "push", "reset", "clean", "filter-branch", "filter-repo", "gc",
    "reflog", "update-ref", "submodule", "clone", "worktree",
}


class GitError(Exception):
    pass


def _subcommand(command: str) -> str:
    try:
        parts = shlex.split(str(command or ""), posix=True)
    except ValueError:
        parts = str(command or "").split()

    for part in parts:
        if part.startswith("-"):
            continue
        return part.lower()
    return ""


class Git:
    """Small, allow-listed git wrapper rooted at the workspace."""

    def __init__(self, root="."):
        self.root = Path(root).resolve()
        self._baseline = None
        self._baseline_skipped = 0
        self._baseline_error = ""
        self._snapshot_error = ""

    @staticmethod
    def available() -> bool:
        return bool(shutil_which("git"))

    def run(self, command, timeout=60):
        command = str(command or "").strip()
        subcommand = _subcommand(command)

        if not subcommand:
            return "Provide a git subcommand, e.g. 'status --short'"

        if subcommand in FORBIDDEN:
            return (
                f"git {subcommand} is not available through this tool. "
                "Run it manually after review."
            )

        if subcommand not in ALLOWED:
            allowed = ", ".join(sorted(ALLOWED))
            return f"Unsupported git subcommand. Allowed: {allowed}"

        try:
            args = ["git", *shlex.split(command, posix=True)]
        except ValueError as exc:
            return f"Invalid git command: {exc}"

        environment = dict(os.environ)
        environment.update({"GIT_PAGER": "cat", "PAGER": "cat", "TERM": "dumb"})

        try:
            result = subprocess.run(
                args,
                cwd=self.root,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=max(1, min(int(timeout), 300)),
                env=environment,
                check=False,
            )
        except subprocess.TimeoutExpired:
            return "Git command timed out"
        except OSError as exc:
            return f"Cannot run git: {exc}"

        output = (result.stdout or "") + (result.stderr or "")
        output = output.strip()

        if len(output) > 20_000:
            output = output[:20_000] + "\n[truncated]"

        return f"Exit code: {result.returncode}\n{output}".rstrip()

    def workspace_diff(self):
        """Return workspace changes from Git or a pre-task filesystem snapshot."""
        if not self._is_repository():
            return self._snapshot_diff()

        return self._git_workspace_diff()

    def capture_fallback_baseline(self):
        """Capture a bounded workspace baseline when the root is not a Git repo."""
        if self._is_repository():
            self._baseline = None
            self._baseline_skipped = 0
            self._baseline_error = ""
            return
        self._baseline, self._baseline_skipped = self._snapshot_files()
        self._baseline_error = self._snapshot_error

    def _is_repository(self):
        try:
            root = subprocess.run(
                ["git", "rev-parse", "--show-toplevel"],
                cwd=self.root, capture_output=True, text=True, timeout=5,
                check=False,
            )
        except (OSError, subprocess.TimeoutExpired):
            return False
        return root.returncode == 0

    def _git_workspace_diff(self):
        chunks = []
        for args in (
            [
                "git", "diff", "--no-ext-diff", "--no-textconv", "--unified=3",
                "--cached", "--", ".",
            ],
            ["git", "diff", "--no-ext-diff", "--no-textconv", "--unified=3", "--", "."],
        ):
            result = self._run_diff_command(args)
            if result.startswith("Workspace diff failed"):
                return result
            if result:
                chunks.append(result)

        try:
            result = subprocess.run(
                ["git", "ls-files", "--others", "--exclude-standard", "-z"],
                cwd=self.root, capture_output=True, timeout=10, check=False,
            )
        except subprocess.TimeoutExpired:
            return "Workspace diff failed: listing untracked files timed out"
        except OSError as exc:
            return f"Workspace diff failed: {exc}"
        if result.returncode:
            return (
                "Workspace diff failed while listing untracked files: "
                + result.stderr.decode("utf-8", errors="replace").strip()
            )

        for raw_path in result.stdout.split(b"\0"):
            if not raw_path:
                continue
            path = Path(os.fsdecode(raw_path))
            candidate = self.root / path
            try:
                canonical = candidate.resolve(strict=True)
                canonical.relative_to(self.root.resolve())
                if candidate.is_symlink() or not canonical.is_file():
                    continue
                if canonical.stat().st_size > MAX_UNTRACKED_FILE_BYTES:
                    chunks.append(f"[untracked file omitted (over 1 MB): {path}]\n")
                    continue
            except (OSError, ValueError):
                continue
            result = self._run_diff_command(
                [
                    "git", "--literal-pathspecs", "diff", "--no-index",
                    "--no-ext-diff", "--no-textconv", "--unified=3",
                    "--", os.devnull, os.fspath(path),
                ],
                expected_codes={0, 1},
            )
            if result.startswith("Workspace diff failed"):
                return result
            if result:
                chunks.append(result)
            if sum(map(len, chunks)) >= MAX_DIFF_CHARS:
                break

        combined = "".join(chunks).strip()
        if not combined:
            return "No workspace changes to show."
        if len(combined) > MAX_DIFF_CHARS:
            marker = "\n[diff truncated]"
            combined = combined[:MAX_DIFF_CHARS - len(marker)] + marker
        return combined

    def _snapshot_files(self):
        files = {}
        skipped = 0
        total_bytes = 0
        walk_errors = []
        try:
            for directory, subdirectories, filenames in os.walk(
                self.root, topdown=True, followlinks=False,
                onerror=walk_errors.append,
            ):
                subdirectories[:] = sorted(
                    name for name in subdirectories
                    if name not in SKIP_SNAPSHOT_DIRS
                    and not Path(directory, name).is_symlink()
                )
                for filename in sorted(filenames):
                    path = Path(directory, filename)
                    try:
                        metadata = path.lstat()
                    except OSError:
                        skipped += 1
                        continue
                    if not stat.S_ISREG(metadata.st_mode):
                        continue
                    if (
                        metadata.st_size > MAX_SNAPSHOT_FILE_BYTES
                        or len(files) >= MAX_SNAPSHOT_FILES
                        or total_bytes + metadata.st_size > MAX_SNAPSHOT_TOTAL_BYTES
                    ):
                        skipped += 1
                        continue
                    relative = path.relative_to(self.root).as_posix()
                    if any(ord(char) < 32 for char in relative):
                        skipped += 1
                        continue
                    try:
                        content = path.read_bytes()
                    except OSError:
                        skipped += 1
                        continue
                    files[relative] = content
                    total_bytes += len(content)
        except OSError as exc:
            self._snapshot_error = f"Cannot scan workspace: {exc}"
            return {}, skipped + 1
        skipped += len(walk_errors)
        self._snapshot_error = (
            f"Cannot read {len(walk_errors)} workspace directories"
            if walk_errors else ""
        )
        return files, skipped

    def _snapshot_diff(self):
        if self._baseline is None:
            return (
                "Filesystem diff baseline is unavailable. Start a new agent task "
                "before requesting a local-directory diff."
            )
        current, skipped = self._snapshot_files()
        errors = [error for error in (self._baseline_error, self._snapshot_error) if error]
        chunks = []
        for path in sorted(self._baseline.keys() | current.keys()):
            before = self._baseline.get(path)
            after = current.get(path)
            if before == after:
                continue
            if (before and b"\0" in before) or (after and b"\0" in after):
                chunks.append(f"Binary file changed: {path}\n")
                continue
            try:
                old_lines = (before or b"").decode("utf-8").splitlines()
                new_lines = (after or b"").decode("utf-8").splitlines()
            except UnicodeDecodeError:
                chunks.append(f"Binary or non-UTF-8 file changed: {path}\n")
                continue
            file_diff = "\n".join(difflib.unified_diff(
                old_lines,
                new_lines,
                fromfile=f"a/{path}" if before is not None else "/dev/null",
                tofile=f"b/{path}" if after is not None else "/dev/null",
                lineterm="",
            ))
            chunks.append(
                file_diff + "\n"
                if file_diff
                else f"File changed (empty file): {path}\n"
            )

        result = "".join(chunks)
        if result:
            result = "Filesystem snapshot diff (not a Git repository):\n\n" + result
        elif skipped + self._baseline_skipped:
            result = "No text changes detected."
        else:
            result = "No workspace changes since this task started."
        omissions = skipped + self._baseline_skipped
        if omissions:
            result += f"\n[{omissions} files were omitted from the bounded snapshot]"
        if errors:
            result += "\n[Filesystem scan limitation: " + "; ".join(errors) + "]"
        if len(result) > MAX_DIFF_CHARS:
            marker = "\n[diff truncated]"
            result = result[:MAX_DIFF_CHARS - len(marker)] + marker
        return result

    def _run_diff_command(self, args, expected_codes=None):
        try:
            result = subprocess.run(
                args,
                cwd=self.root,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=20,
                check=False,
            )
        except subprocess.TimeoutExpired:
            return "Workspace diff failed: git diff timed out"
        except OSError as exc:
            return f"Workspace diff failed: {exc}"
        if result.returncode not in (expected_codes or {0}):
            detail = (result.stderr or "").strip()
            return f"Workspace diff failed (exit {result.returncode}): {detail}"
        return result.stdout


def shutil_which(program: str) -> str | None:
    from shutil import which
    return which(program)
