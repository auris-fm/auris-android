#!/usr/bin/env python3
"""Prove a Spotless-only change is formatting, not behaviour.

A whole-repository `spotlessApply` touches dozens of files at once, and "the diff looks like
whitespace" is not evidence: an import can be dropped, a statement can move between blocks, a
comment can be lost, a space can vanish from a message. This checks every changed file against
its committed version and refuses anything it cannot account for.

The file is split into CODE and LITERAL spans first. Everything below applies to code only;
literal text is carried through untouched, so no transform can reach inside a string -- including
triple-quoted raw strings, `${...}` templates and backtick identifiers, which a per-line quote scanner
would mis-read.

A file passes if any of these holds:

  A. Its lines are the same, IN ORDER, with layout whitespace removed. Import lines are compared
     separately as a set, because ktlint sorts them.
  B. Its code token stream is unchanged after removing layout whitespace, `;` separators inside
     one-line lambdas and trailing commas, allowing two named ktlint edits: braces added around a
     single-expression `else`, and a redundant `: Unit` dropped from a block-bodied function.
     This path exists because ktlint also joins and splits statements across lines.
  C. Failing those, its code tokens are unchanged in order and its comment lines are the same
     multiset -- permitting only a comment MOVING (ktlint puts a misplaced comment above its
     annotation), not a comment being reworded or deleted.

Root-level `.kts` files are included, mirroring the Spotless `kotlinGradle` target.

Usage: spotless-formatting-equivalence.py [<base-ref>]   (default HEAD)
"""
import collections
import re
import subprocess
import sys


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout


def _skip_template(text, start):
    """Return the index just past a `${...}` template beginning at `start`.

    The template is part of the surrounding literal, so its contents must not be read as code:
    a nested string inside it would otherwise close the outer literal early, and everything
    after that quote would be treated as layout. Track brace depth and skip nested literals.
    """
    j = start + 2
    depth = 1
    n = len(text)
    while j < n and depth:
        ch = text[j]
        if ch in '"`' or (ch == "'" and _is_char_literal(text, j)):
            quote = ch
            j += 1
            while j < n:
                if quote != "`" and text[j] == "\\":
                    j += 2
                    continue
                if text[j] == quote:
                    j += 1
                    break
                j += 1
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
        j += 1
    return j


def _is_char_literal(text, i):
    """True when the quote at i opens a Kotlin character literal rather than something else.

    Kotlin has no single-quoted strings, so a stray apostrophe (in a comment, say) must not open
    a span: it would swallow the code after it. Accept only '\\x' and 'x' shapes.
    """
    if text.startswith("'\\", i):
        j = i + 2
        while j < len(text) and text[j] != "'" and text[j] != "\n":
            j += 1
        return j < len(text) and text[j] == "'"
    return i + 2 < len(text) and text[i + 2] == "'" and text[i + 1] != "\n"


TRIPLE = chr(34) * 3


def split_spans(text):
    '''Split source into [('code', s) | ('lit', s)] spans.

    Handles // and /* */ comments (comments are code here; they are handled separately),
    ordinary quoted strings with escapes, triple-quoted raw strings (no escapes inside), and
    backtick identifiers. A `${...}` template inside a string stays part of the literal: its
    contents are compared verbatim, which is stricter than needed and never wrong.
    '''
    spans = []
    buf = []
    i = 0
    n = len(text)

    def flush_code():
        if buf:
            spans.append(("code", "".join(buf)))
            buf.clear()

    while i < n:
        ch = text[i]
        if text.startswith(TRIPLE, i):
            flush_code()
            end = text.find(TRIPLE, i + 3)
            end = n if end == -1 else end + 3
            spans.append(("lit", text[i:end]))
            i = end
            continue
        if ch in '"`' or (ch == "'" and _is_char_literal(text, i)):
            flush_code()
            j = i + 1
            while j < n:
                if ch != "`" and text[j] == "\\":
                    j += 2          # an escape, in a string OR a char literal ('\\'')
                    continue
                if ch == '"' and text.startswith("${", j):
                    j = _skip_template(text, j)
                    continue
                if text[j] == ch:
                    j += 1
                    break
                if text[j] == "\n" and ch == '"':
                    break  # unterminated on this line; stop rather than swallow the file
                j += 1
            spans.append(("lit", text[i:j]))
            i = j
            continue
        if text.startswith("//", i):
            end = text.find("\n", i)
            end = n if end == -1 else end
            buf.append(text[i:end])
            i = end
            continue
        if text.startswith("/*", i):
            end = text.find("*/", i + 2)
            end = n if end == -1 else end + 2
            buf.append(text[i:end])
            i = end
            continue
        buf.append(ch)
        i += 1
    flush_code()
    return spans


def strip_code_whitespace(code):
    return re.sub(r"\s+", "", code)


def render(text, transform):
    """Apply `transform` to code spans only; literals pass through verbatim."""
    return "".join(transform(s) if kind == "code" else s for kind, s in split_spans(text))


def strip_layout(text):
    return render(text, strip_code_whitespace)


def tokens(text):
    def transform(code):
        t = strip_code_whitespace(code).replace(";", "")
        t = re.sub(r",([)}])", r"\1", t)          # trailing commas ktlint adds
        t = t.replace("):Unit{", "){")            # redundant Unit on a block body
        # ktlint wraps a single-expression `else` in braces. Strip that ONE added pair so the
        # braced spelling compares against the unbraced one. The inner expression may not contain
        # braces, so this cannot swallow a real block.
        t = re.sub(r"\}else\{([^{}]*?)\}", r"}else\1", t)
        return t

    return render(text, transform)


def is_import(line, inside, start):
    """An import only counts as one outside a literal: a raw string can contain such a line."""
    if line_is_literal(inside, start, line):
        return False
    return line.strip().startswith("import ")


def split_imports(text):
    inside = literal_mask(text)
    imports, rest = [], []
    pos = 0
    for line in text.split("\n"):
        (imports if is_import(line, inside, pos) else rest).append(line)
        pos += len(line) + 1
    return sorted(l.strip() for l in imports), "\n".join(rest)


def literal_mask(text):
    """Per-character flags: True where the character belongs to a string/char/backtick literal."""
    inside = [False] * len(text)
    pos = 0
    for kind, chunk in split_spans(text):
        if kind == "lit":
            for k in range(pos, pos + len(chunk)):
                inside[k] = True
        pos += len(chunk)
    return inside


def line_is_literal(inside, start, line):
    """True when any non-whitespace character of this line sits inside a literal.

    Comment-ness and blank-line-ness must be decided from POSITION, not from the line's own
    characters: a raw string can contain a line that starts with `//`, and treating it as a
    comment would normalise its whitespace away.
    """
    # A blank line has no characters to test, so ask about its POSITION: a newline that falls
    # inside a literal span is part of that string's content.
    if not line.strip():
        return start < len(inside) and inside[start]
    for offset, ch in enumerate(line):
        if not ch.isspace() and inside[start + offset]:
            return True
    return False


def strip_line(line, inside, start):
    kept = []
    quote = None
    for offset, ch in enumerate(line):
        if inside[start + offset]:
            kept.append(ch)
            continue
        if quote:
            kept.append(ch)
            if ch == quote:
                quote = None
        elif ch in '"`':
            quote = ch
            kept.append(ch)
        elif not ch.isspace():
            kept.append(ch)
    return "".join(kept)


def ordered_lines(text):
    """Non-blank lines in order, layout whitespace removed -- except inside a multi-line literal.

    A raw string's interior lines ARE content: squeezing them there would make an edited message
    compare equal. A blank line inside a literal is content too.
    """
    inside = literal_mask(text)
    out = []
    pos = 0
    for line in text.split("\n"):
        literal = line_is_literal(inside, pos, line)
        keep = (line.strip() or literal) and not is_import(line, inside, pos)
        if keep:
            out.append(strip_line(line, inside, pos))
        pos += len(line) + 1
    return out


def is_comment(line, inside, start):
    if line_is_literal(inside, start, line):
        return False        # a `//` inside a raw string is text, not a comment
    stripped = line.strip()
    return stripped.startswith("//") or stripped.startswith("/*") or stripped.startswith("*")


def partition_comments(text):
    inside = literal_mask(text)
    code, comments = [], []
    pos = 0
    for line in text.split("\n"):
        if is_comment(line, inside, pos):
            comments.append(strip_line(line, inside, pos))
        else:
            code.append(line)
        pos += len(line) + 1
    return "\n".join(code), collections.Counter(comments)


def code_tokens(text):
    return tokens(partition_comments(text)[0])


def comment_multiset(text):
    return partition_comments(text)[1]


def equivalent(before, after):
    imports_before, rest_before = split_imports(before)
    imports_after, rest_after = split_imports(after)
    if imports_before != imports_after:
        return False
    if ordered_lines(before) == ordered_lines(after):
        return True
    if tokens(rest_before) == tokens(rest_after):
        return True
    return code_tokens(rest_before) == code_tokens(rest_after) and comment_multiset(
        before
    ) == comment_multiset(after)


def main():
    base = sys.argv[1] if len(sys.argv) > 1 else "HEAD"
    # Modified or renamed files only: a file the change adds does not exist on the base, so
    # `git show base:path` would fail, and a new file has no before-side to compare anyway.
    # Deletions are not formatting questions.
    # A rename's new path does not exist on the base, so the name-status form is used and the
    # before-side is read from the old path.
    entries = [
        line.split("\t")
        for line in git("diff", "--name-status", "-M", "--diff-filter=MR", base).split("\n")
        if line
    ]

    def in_scope(path: str) -> bool:
        return path.endswith(".kt") or (path.endswith(".kts") and "/" not in path)

    entries = [status for status in entries if in_scope(status[-1])]
    if not entries:
        print("no Kotlin files changed")
        return 0
    unexplained = []
    for status in entries:
        new = status[-1]
        before = git("show", f"{base}:{status[1] if status[0].startswith('R') else new}")
        with open(new, encoding="utf-8") as handle:
            after = handle.read()
        if not equivalent(before, after):
            unexplained.append(new)
    print(f"{len(entries)} Kotlin file(s) checked, {len(unexplained)} not accounted for")
    for path in unexplained:
        print(f"  NOT FORMATTING-ONLY: {path}")
    return 1 if unexplained else 0


if __name__ == "__main__":
    sys.exit(main())
