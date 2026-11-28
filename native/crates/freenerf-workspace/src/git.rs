//! Allow-listed git wrapper rooted at the workspace.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Arc, Mutex};

use crate::terminal::Terminal;
use walkdir::WalkDir;

const MAX_SNAPSHOT_FILES: usize = 2_000;
const MAX_SNAPSHOT_FILE_BYTES: u64 = 512_000;
const MAX_SNAPSHOT_TOTAL_BYTES: u64 = 8_000_000;
const MAX_DIFF_CHARS: usize = 40_000;
const SKIP_SNAPSHOT_DIRS: &[&str] = &[
    ".git",
    ".freenerf",
    ".venv",
    "venv",
    "node_modules",
    "__pycache__",
    ".pytest_cache",
    ".mypy_cache",
    "target",
    "build",
    ".gradle",
];

const READ_ONLY: &[&str] = &[
    "status", "diff", "log", "show", "branch", "rev-parse", "ls-files", "blame", "describe",
    "remote", "stash", "tag",
];

const ALLOWED_EXTRA: &[&str] = &["add", "commit", "checkout", "restore", "config"];

const FORBIDDEN: &[&str] = &[
    "push",
    "reset",
    "clean",
    "filter-branch",
    "filter-repo",
    "gc",
    "reflog",
    "update-ref",
    "submodule",
    "clone",
    "worktree",
];

#[derive(Debug, Clone)]
pub struct Git {
    root: PathBuf,
    fallback_baseline: Arc<Mutex<Option<WorkspaceSnapshot>>>,
}

#[derive(Debug, Default)]
struct WorkspaceSnapshot {
    files: BTreeMap<String, Vec<u8>>,
    skipped: usize,
}

impl Git {
    pub fn new(root: impl AsRef<Path>) -> Self {
        Self {
            root: root.as_ref().to_path_buf(),
            fallback_baseline: Arc::new(Mutex::new(None)),
        }
    }

    pub fn available() -> bool {
        Terminal::which("git").is_some() || Path::new("/system/bin/git").exists()
    }

    pub fn run(&self, command: &str, timeout: u64) -> String {
        let command = command.trim();
        let subcommand = subcommand_of(command);

        if subcommand.is_empty() {
            return "Provide a git subcommand, e.g. 'status --short'".into();
        }
        if FORBIDDEN.contains(&subcommand.as_str()) {
            return format!(
                "git {subcommand} is not available through this tool. Run it manually after review."
            );
        }
        if !READ_ONLY.contains(&subcommand.as_str())
            && !ALLOWED_EXTRA.contains(&subcommand.as_str())
        {
            let mut allowed: Vec<&str> = READ_ONLY.iter().chain(ALLOWED_EXTRA.iter()).copied().collect();
            allowed.sort_unstable();
            return format!("Unsupported git subcommand. Allowed: {}", allowed.join(", "));
        }

        let args = match split_args(command) {
            Some(args) => args,
            None => return "Invalid git command".into(),
        };

        let Some(git) = Terminal::which("git") else {
            return "git is not installed in this Android environment. Install it in Termux \
                    and use Termux integration, or use run_shell for other tools."
                .into();
        };

        let output = Command::new(git)
            .args(&args)
            .current_dir(&self.root)
            .env("GIT_PAGER", "cat")
            .env("PAGER", "cat")
            .env("GIT_TERMINAL_PROMPT", "0")
            .env("TERM", "dumb")
            .output();

        match output {
            Ok(result) => {
                let mut text = String::from_utf8_lossy(&result.stdout).to_string();
                text.push_str(&String::from_utf8_lossy(&result.stderr));
                let text = text.trim();
                let mut text = text.to_string();
                if text.chars().count() > 20_000 {
                    text = text.chars().take(20_000).collect::<String>() + "\n[truncated]";
                }
                let _ = timeout;
                format!(
                    "Exit code: {}\n{}",
                    result.status.code().unwrap_or(-1),
                    text
                )
                .trim_end()
                .to_string()
            }
            Err(e) => format!("Cannot run git: {e}"),
        }
    }

    pub fn capture_fallback_baseline(&self) -> freenerf_core::Result<()> {
        let is_repository = Terminal::which("git").is_some_and(|git| {
            Command::new(git)
                .args(["rev-parse", "--show-toplevel"])
                .current_dir(&self.root)
                .output()
                .is_ok_and(|output| output.status.success())
        });
        let mut baseline = self.fallback_baseline.lock().map_err(|_| {
            freenerf_core::Error::Tool("Filesystem diff baseline lock was poisoned".into())
        })?;
        if is_repository {
            *baseline = None;
        } else {
            *baseline = Some(self.capture_snapshot());
        }
        Ok(())
    }

    pub fn workspace_diff(&self) -> freenerf_core::Result<String> {
        let Some(git) = Terminal::which("git") else {
            return self.filesystem_diff();
        };
        let is_repository = Command::new(&git)
            .args(["rev-parse", "--show-toplevel"])
            .current_dir(&self.root)
            .output()
            .is_ok_and(|output| output.status.success());
        if !is_repository {
            return self.filesystem_diff();
        }
        let run = |args: &[&std::ffi::OsStr], allow_diff_status: bool| {
            let output = Command::new(&git)
                .args(args)
                .current_dir(&self.root)
                .env("GIT_PAGER", "cat")
                .env("PAGER", "cat")
                .env("GIT_TERMINAL_PROMPT", "0")
                .output()
                .map_err(|error| {
                    freenerf_core::Error::Tool(format!("Cannot run git diff: {error}"))
                })?;
            if !output.status.success() && !(allow_diff_status && output.status.code() == Some(1)) {
                return Err(freenerf_core::Error::Tool(format!(
                    "git diff failed: {}",
                    String::from_utf8_lossy(&output.stderr).trim()
                )));
            }
            Ok(String::from_utf8_lossy(&output.stdout).into_owned())
        };

        let canonical_root = self
            .root
            .canonicalize()
            .unwrap_or_else(|_| self.root.clone());
        let mut chunks = Vec::new();
        for args in [
            vec![
                "diff",
                "--no-ext-diff",
                "--no-textconv",
                "--unified=3",
                "--cached",
                "--",
                ".",
            ],
            vec!["diff", "--no-ext-diff", "--no-textconv", "--unified=3", "--", "."],
        ] {
            let output = run(
                &args.iter().map(std::ffi::OsStr::new).collect::<Vec<_>>(),
                false,
            )?;
            if !output.is_empty() {
                chunks.push(output);
            }
        }

        let paths = Command::new(&git)
            .args(["ls-files", "--others", "--exclude-standard", "-z"])
            .current_dir(&self.root)
            .output()
            .map_err(|error| {
                freenerf_core::Error::Tool(format!("Cannot list untracked files for diff: {error}"))
            })?;
        if !paths.status.success() {
            return Err(freenerf_core::Error::Tool(format!(
                "Cannot list untracked files for diff: {}",
                String::from_utf8_lossy(&paths.stderr).trim()
            )));
        }

        for raw_path in paths
            .stdout
            .split(|byte| *byte == 0)
            .filter(|path| !path.is_empty())
        {
            let Ok(path) = std::str::from_utf8(raw_path) else {
                continue;
            };
            let candidate = self.root.join(path);
            let Ok(metadata) = std::fs::symlink_metadata(&candidate) else {
                continue;
            };
            if !metadata.file_type().is_file() {
                continue;
            }
            let Ok(canonical) = candidate.canonicalize() else {
                continue;
            };
            if !canonical.starts_with(&canonical_root) {
                continue;
            }
            if metadata.len() > 1_000_000 {
                chunks.push(format!("[untracked file omitted (over 1 MB): {path}]\n"));
                continue;
            }
            let args = [
                std::ffi::OsStr::new("--literal-pathspecs"),
                std::ffi::OsStr::new("diff"),
                std::ffi::OsStr::new("--no-index"),
                std::ffi::OsStr::new("--no-ext-diff"),
                std::ffi::OsStr::new("--no-textconv"),
                std::ffi::OsStr::new("--unified=3"),
                std::ffi::OsStr::new("--"),
                std::ffi::OsStr::new("/dev/null"),
                std::ffi::OsStr::new(path),
            ];
            let output = run(&args, true)?;
            if !output.is_empty() {
                chunks.push(output);
            }
            if chunks.iter().map(String::len).sum::<usize>() >= 40_000 {
                break;
            }
        }

        let combined = chunks.concat();
        if combined.trim().is_empty() {
            return Ok("No workspace changes to show.".into());
        }
        let marker = "\n[diff truncated]";
        let char_limit = if combined.chars().count() > MAX_DIFF_CHARS {
            MAX_DIFF_CHARS - marker.chars().count()
        } else {
            MAX_DIFF_CHARS
        };
        let mut output: String = combined.chars().take(char_limit).collect();
        if combined.chars().count() > MAX_DIFF_CHARS {
            output.push_str(marker);
        }
        Ok(output)
    }

    fn filesystem_diff(&self) -> freenerf_core::Result<String> {
        let baseline = self.fallback_baseline.lock().map_err(|_| {
            freenerf_core::Error::Tool("Filesystem diff baseline lock was poisoned".into())
        })?;
        let baseline = baseline.as_ref().ok_or_else(|| {
            freenerf_core::Error::Tool(
                "No local-directory baseline is available. Start an agent task before requesting its diff.".into(),
            )
        })?;
        let current = self.capture_snapshot();
        let mut output = String::new();
        let paths: BTreeSet<&str> = baseline
            .files
            .keys()
            .chain(current.files.keys())
            .map(String::as_str)
            .collect();
        for path in paths {
            let before = baseline.files.get(path);
            let after = current.files.get(path);
            if before == after {
                continue;
            }
            output.push_str(&format_file_diff(
                path,
                before.map(Vec::as_slice),
                after.map(Vec::as_slice),
            ));
            if output.chars().count() >= MAX_DIFF_CHARS {
                break;
            }
        }

        if output.is_empty() {
            output.push_str(if baseline.skipped + current.skipped > 0 {
                "No text changes detected."
            } else {
                "No workspace changes since this task started."
            });
        } else {
            output.insert_str(0, "Filesystem snapshot diff (not a Git repository):\n\n");
        }
        let omitted = baseline.skipped + current.skipped;
        if omitted > 0 {
            output.push_str(&format!(
                "\n[{omitted} files were omitted from the bounded snapshot]"
            ));
        }
        if output.chars().count() > MAX_DIFF_CHARS {
            let marker = "\n[diff truncated]";
            let limit = MAX_DIFF_CHARS - marker.chars().count();
            output = output.chars().take(limit).collect::<String>() + marker;
        }
        Ok(output)
    }

    fn capture_snapshot(&self) -> WorkspaceSnapshot {
        let mut snapshot = WorkspaceSnapshot::default();
        let mut total_bytes = 0u64;
        let entries = WalkDir::new(&self.root)
            .follow_links(false)
            .sort_by_file_name()
            .into_iter()
            .filter_entry(|entry| {
                if entry.depth() == 0 || !entry.file_type().is_dir() {
                    return true;
                }
                entry
                    .file_name()
                    .to_str()
                    .is_some_and(|name| !SKIP_SNAPSHOT_DIRS.contains(&name))
            });

        for item in entries {
            let Ok(entry) = item else {
                snapshot.skipped += 1;
                continue;
            };
            if !entry.file_type().is_file() {
                continue;
            }
            if snapshot.files.len() >= MAX_SNAPSHOT_FILES {
                snapshot.skipped += 1;
                break;
            }
            let Ok(metadata) = entry.metadata() else {
                snapshot.skipped += 1;
                continue;
            };
            if metadata.len() > MAX_SNAPSHOT_FILE_BYTES
                || total_bytes + metadata.len() > MAX_SNAPSHOT_TOTAL_BYTES
            {
                snapshot.skipped += 1;
                continue;
            }
            let Ok(relative) = entry.path().strip_prefix(&self.root) else {
                snapshot.skipped += 1;
                continue;
            };
            let path = relative.to_string_lossy().replace('\\', "/");
            if path.chars().any(char::is_control) {
                snapshot.skipped += 1;
                continue;
            }
            match std::fs::read(entry.path()) {
                Ok(contents) => {
                    total_bytes += contents.len() as u64;
                    snapshot.files.insert(path, contents);
                }
                Err(_) => snapshot.skipped += 1,
            }
        }
        snapshot
    }
}

fn format_file_diff(path: &str, before: Option<&[u8]>, after: Option<&[u8]>) -> String {
    if before.is_some_and(|bytes| bytes.contains(&0))
        || after.is_some_and(|bytes| bytes.contains(&0))
    {
        return format!("Binary file changed: {path}\n");
    }
    let old_text = before.map(std::str::from_utf8);
    let new_text = after.map(std::str::from_utf8);
    if old_text.as_ref().is_some_and(Result::is_err)
        || new_text.as_ref().is_some_and(Result::is_err)
    {
        return format!("Binary or non-UTF-8 file changed: {path}\n");
    }
    let old_lines = old_text
        .and_then(Result::ok)
        .map(split_lines)
        .unwrap_or_default();
    let new_lines = new_text
        .and_then(Result::ok)
        .map(split_lines)
        .unwrap_or_default();
    if old_lines == new_lines {
        return format!("File changed (newline or encoding difference): {path}\n");
    }

    let mut prefix = 0;
    while prefix < old_lines.len()
        && prefix < new_lines.len()
        && old_lines[prefix] == new_lines[prefix]
    {
        prefix += 1;
    }
    let mut suffix = 0;
    while suffix < old_lines.len().saturating_sub(prefix)
        && suffix < new_lines.len().saturating_sub(prefix)
        && old_lines[old_lines.len() - 1 - suffix] == new_lines[new_lines.len() - 1 - suffix]
    {
        suffix += 1;
    }

    let old_start = prefix.saturating_sub(1);
    let new_start = prefix.saturating_sub(1);
    let old_change_end = old_lines.len() - suffix;
    let new_change_end = new_lines.len() - suffix;
    let old_end = (old_change_end + usize::from(suffix > 0)).min(old_lines.len());
    let new_end = (new_change_end + usize::from(suffix > 0)).min(new_lines.len());
    let old_count = old_end - old_start;
    let new_count = new_end - new_start;
    let old_line = if old_count == 0 {
        old_start
    } else {
        old_start + 1
    };
    let new_line = if new_count == 0 {
        new_start
    } else {
        new_start + 1
    };

    let mut diff = format!(
        "--- {}\n+++ {}\n@@ -{old_line},{old_count} +{new_line},{new_count} @@\n",
        if before.is_some() {
            format!("a/{path}")
        } else {
            "/dev/null".into()
        },
        if after.is_some() {
            format!("b/{path}")
        } else {
            "/dev/null".into()
        },
    );
    for line in &old_lines[old_start..prefix] {
        diff.push(' ');
        diff.push_str(line);
        diff.push('\n');
    }
    for line in &old_lines[prefix..old_change_end] {
        diff.push('-');
        diff.push_str(line);
        diff.push('\n');
    }
    for line in &new_lines[prefix..new_change_end] {
        diff.push('+');
        diff.push_str(line);
        diff.push('\n');
    }
    if suffix > 0 {
        diff.push(' ');
        diff.push_str(old_lines[old_change_end]);
        diff.push('\n');
    }
    diff
}

fn split_lines(text: &str) -> Vec<&str> {
    text.split_terminator('\n')
        .map(|line| line.strip_suffix('\r').unwrap_or(line))
        .collect()
}

fn subcommand_of(command: &str) -> String {
    split_args(command)
        .unwrap_or_default()
        .into_iter()
        .find(|part| !part.starts_with('-'))
        .map(|part| part.to_ascii_lowercase())
        .unwrap_or_default()
}

fn split_args(command: &str) -> Option<Vec<String>> {
    let mut args = Vec::new();
    let mut current = String::new();
    let mut quote: Option<char> = None;
    let mut started = false;

    for ch in command.chars() {
        match quote {
            Some(q) if ch == q => {
                quote = None;
                started = true;
            }

            Some(_) => {
                current.push(ch);
                started = true;
            }
            None => match ch {
                '\'' | '"' => {
                    quote = Some(ch);
                    started = true;
                }
                c if c.is_whitespace() => {
                    if started || !current.is_empty() {
                        args.push(std::mem::take(&mut current));
                        started = false;
                    }
                }
                c => {
                    current.push(c);
                    started = true;
                }
            },
        }
    }

    if quote.is_some() {
        return None;
    }
    if started || !current.is_empty() {
        args.push(current);
    }

    Some(args)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn parses_quoted_arguments() {
        assert_eq!(
            split_args("commit -m \"hello world\"").unwrap(),
            vec!["commit", "-m", "hello world"]
        );
        assert!(split_args("commit -m \"oops").is_none());
    }

    #[test]
    fn rejects_forbidden_and_unknown_subcommands() {
        let git = Git::new(".");
        assert!(git.run("push origin main", 30).contains("not available"));
        assert!(git.run("frobnicate", 30).contains("Unsupported"));
        assert!(git.run("", 30).contains("Provide a git subcommand"));
    }

    #[test]
    fn workspace_diff_includes_tracked_and_untracked_changes() {
        let directory = tempfile::tempdir().unwrap();
        let root = directory.path();
        let git = Terminal::which("git").expect("git is required for this test");
        let run = |args: &[&str]| {
            let output = Command::new(&git)
                .args(args)
                .current_dir(root)
                .output()
                .unwrap();
            assert!(
                output.status.success(),
                "{}",
                String::from_utf8_lossy(&output.stderr)
            );
        };

        run(&["init", "-q"]);
        run(&["config", "user.email", "test@example.com"]);
        run(&["config", "user.name", "Test"]);
        fs::write(root.join("tracked.txt"), "before\n").unwrap();
        run(&["add", "tracked.txt"]);
        run(&["commit", "-qm", "initial"]);
        fs::write(root.join("tracked.txt"), "after\n").unwrap();
        fs::write(root.join("new.txt"), "new content\n").unwrap();

        let diff = Git::new(root).workspace_diff().unwrap();
        assert!(diff.contains("tracked.txt"));
        assert!(diff.contains("-before"));
        assert!(diff.contains("+after"));
        assert!(diff.contains("new.txt"));
        assert!(diff.contains("+new content"));
    }

    #[test]
    fn workspace_diff_compares_a_local_directory_snapshot() {
        let directory = tempfile::tempdir().unwrap();
        let root = directory.path();
        fs::write(root.join("changed.txt"), "before\n").unwrap();
        fs::write(root.join("deleted.txt"), "remove me\n").unwrap();
        let git = Git::new(root);
        git.capture_fallback_baseline().unwrap();

        fs::write(root.join("changed.txt"), "after\n").unwrap();
        fs::write(root.join("added.txt"), "new file\n").unwrap();
        fs::remove_file(root.join("deleted.txt")).unwrap();

        let diff = git.workspace_diff().unwrap();
        assert!(diff.contains("Filesystem snapshot diff (not a Git repository)"));
        assert!(diff.contains("-before") && diff.contains("+after"));
        assert!(diff.contains("added.txt") && diff.contains("+new file"));
        assert!(diff.contains("deleted.txt") && diff.contains("-remove me"));
    }

    #[test]
    fn workspace_diff_reports_binary_and_empty_local_files() {
        let directory = tempfile::tempdir().unwrap();
        let root = directory.path();
        fs::write(root.join("image.bin"), b"\0before").unwrap();
        let git = Git::new(root);
        git.capture_fallback_baseline().unwrap();

        fs::write(root.join("image.bin"), b"\0after").unwrap();
        fs::write(root.join("empty.txt"), b"").unwrap();

        let diff = git.workspace_diff().unwrap();
        assert!(diff.contains("Binary file changed: image.bin"));
        assert!(diff.contains("File changed (newline or encoding difference): empty.txt"));
    }

    #[test]
    fn workspace_diff_caps_local_snapshot_output() {
        let directory = tempfile::tempdir().unwrap();
        let root = directory.path();
        fs::write(root.join("changed.txt"), "before\n").unwrap();
        let git = Git::new(root);
        git.capture_fallback_baseline().unwrap();

        fs::write(root.join("changed.txt"), "changed line\n".repeat(10_000)).unwrap();

        let diff = git.workspace_diff().unwrap();
        assert!(diff.chars().count() <= MAX_DIFF_CHARS);
        assert!(diff.ends_with("[diff truncated]"));
    }
}
