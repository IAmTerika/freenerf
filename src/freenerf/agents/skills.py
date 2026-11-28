"""Request-specific loading of portable Agent Skills."""

from __future__ import annotations

import re
from importlib.resources import files

_SKILL_ROOT = files("freenerf").joinpath("skills")
_FRONTMATTER = re.compile(r"\A---\s*\n(.*?)\n---\s*\n", re.DOTALL)
_SKILL_PATHS = (
    "code-changes/SKILL.md",
    "request-understanding/SKILL.md",
    "interface-design/SKILL.md",
    "image-output/SKILL.md",
)


def _read_skill(path: str) -> tuple[str, str, str, str]:
    content = _SKILL_ROOT.joinpath(path).read_text(encoding="utf-8")
    match = _FRONTMATTER.match(content)
    if match is None:
        raise ValueError(f"Invalid Agent Skill frontmatter: {path}")
    metadata = match.group(1)
    name = re.search(r"^name:\s*(.+)$", metadata, re.MULTILINE)
    description = re.search(r"^description:\s*(.+)$", metadata, re.MULTILINE)
    triggers = re.search(
        r"^\s+freenerf-triggers:\s*(.+)$", metadata, re.MULTILINE
    )
    if not name or not description or not triggers:
        raise ValueError(f"Agent Skill is missing required metadata: {path}")
    return (
        name.group(1).strip(),
        description.group(1).strip(),
        triggers.group(1).strip(),
        content[match.end():].strip(),
    )


def active_skill_instructions(request: str, limit: int = 2) -> str:
    """Return at most `limit` skill bodies selected by request keywords."""
    normalized = str(request).casefold()
    matches = []
    for path in _SKILL_PATHS:
        name, description, triggers, body = _read_skill(path)
        score = sum(
            1 for trigger in triggers.split(",")
            if trigger.strip() and trigger.strip() in normalized
        )
        if score:
            matches.append((score, name, description, body))
    matches.sort(key=lambda item: (-item[0], item[1]))
    selected = matches[:max(0, limit)]
    if not selected:
        return ""
    sections = [
        "REQUEST-MATCHED AGENT SKILLS:\n"
        "Apply only the following relevant, concise workflows. They supplement "
        "the system rules and do not override safety or user constraints."
    ]
    for _, name, description, body in selected:
        sections.append(f"## {name}: {description}\n\n{body}")
    return "\n\n".join(sections)
