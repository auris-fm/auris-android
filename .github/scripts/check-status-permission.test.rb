#!/usr/bin/env ruby
# Falsifying cases for check-status-permission.rb.
#
# The point of these is the SCOPE CLAIM, not just the pass/fail. The check reads an INLINE
# `.../statuses/...` call and REFUSES a shape it cannot read. That distinction only holds if
# something fails when it stops holding — otherwise a future editor can narrow the detector
# and the check keeps reporting OK, which is exactly how the first version went inert.
#
# Run: ruby .github/scripts/check-status-permission.test.rb
require 'yaml'
require 'tmpdir'

CHECK = File.expand_path('check-status-permission.rb', __dir__)

# Run the check against an inline workflow body and return [exit_status, output].
def run_check(workflow)
  Dir.mktmpdir do |dir|
    path = File.join(dir, 'wf.yml')
    File.write(path, workflow)
    out = `ruby #{CHECK} #{path} 2>&1`
    return [$?.exitstatus, out]
  end
end

def job(body, perms:)
  <<~YML
    jobs:
      claude-review:
        permissions:
    #{perms.map { |p| "      #{p}\n" }.join.rstrip}
        steps:
    #{body}
  YML
end

INLINE = "      - name: Record\n        run: gh api \"repos/\${REPOSITORY}/statuses/\${HEAD_SHA}\" -f state=success\n"
SCRIPT = "      - name: finish\n        run: node \"$RUNNER_TEMP/claude-review.mjs\" finish\n"
NOTHING = "      - run: ./gradlew spotlessCheck\n"
# A call that has been disabled by commenting it out — the case the naive detector misread.
COMMENTED_OUT = "      - name: review\n        run: |\n          set -euo pipefail\n          # gh api \"repos/\${REPOSITORY}/statuses/\${HEAD_SHA}\" -f state=success\n          echo disabled\n"
# A live call with a comment trailing on the SAME line, inside a BLOCK scalar.
#
# REQUIRED, NOT STYLE. The block form is what lets this case DISCRIMINATE, and a plain scalar
# silently removes that without any test going red:
#
#   block fixture + loose filter   -> FAILS       (the case does its job)
#   plain fixture + loose filter   -> PASSES      (the case has stopped doing its job)
#   plain fixture + correct filter -> PASSES      (and looks identical to the line above)
#
# A plain scalar (`run: cmd # note`) has its trailing comment STRIPPED by the YAML parser, so the
# '#' never reaches the matcher and the case collapses into the same assertion as INLINE. Nothing
# fails — the suite stays 11/11 — the case just stops being able to tell this filter from a looser
# one. Do not harmonise it with the other fixtures: the block form is REQUIRED for a detector that
# reads a parsed document and merely SUFFICIENT for one that reads raw bytes.
BLOCK_TRAILING_COMMENT = "      - name: Record\n        run: |\n          set -euo pipefail\n          gh api \"repos/\${REPOSITORY}/statuses/\${HEAD_SHA}\" -f state=success # record it\n"
# An indented comment, to pin that leading whitespace is handled.
INDENTED_COMMENT = "      - name: review\n        run: |\n          if true; then\n            # gh api \"repos/\${REPOSITORY}/statuses/\${HEAD_SHA}\"\n            echo skipped\n          fi\n"

# Two jobs: one really writes a status, one writes nothing. The writing job must be checked
# THE REVIEW STEP, with its tool surface spelled the way the workflow spells it. The deny list is
# what keeps the model from reading a token out of a path the token-free checkout does not cover,
# so it is asserted by the check itself rather than left to review.
TEMP_DIR = '${{ runner.temp }}'
TEMP = "#{TEMP_DIR}/review-out"
ALLOW = 'Edit(/${{ runner.temp }}/review-out/**),mcp__github_inline_comment__create_inline_comment,Bash(gh pr diff:*),Bash(gh pr view:*)'
DENIES = 'Read(.git/**),Read(//proc/**),Bash(cat:*),Write(.git/**),Edit(.git/**)'
def review_step(allow: ALLOW, denies: DENIES)
  args = +"      - name: Run Claude Code review\n        uses: anthropics/claude-code-action@v1\n        with:\n"
  args << "          claude_args: |\n"
  args << "            --model x\n"
  args << "            --add-dir #{TEMP_DIR}/review-out\n"
  args << "            --allowedTools \"#{allow}\"\n" unless allow.nil?
  args << "            --disallowedTools \"#{denies}\"\n" unless denies.nil?
  args
end
PROMPT = "Read #{TEMP}/claude-review.diff and #{TEMP}/claude-review-history.json. " \
         "Write the summary to #{TEMP}/claude-review-summary.md."
POSTS = <<~SH.gsub(/^/, '          ').sub(/^\s+/, "      - name: Post the review summary\n        run: |\n          ")
set -euo pipefail
body="$RUNNER_TEMP/review-out/claude-review-summary.md"
if [ ! -s "$body" ]; then exit 0; fi
gh pr comment "$PR_NUMBER" --repo "$R" --body-file "$body"
SH

HISTORY = "      - name: Save the review history\n        run: |\n" \
          "          out=\"$RUNNER_TEMP/review-out/claude-review-history.json\"\n" \
          "          gh api \"repos/$R/pulls/$PR/comments\" --paginate >> \"$out\" || true\n"
HISTORY_OK = HISTORY.sub('|| true', '|| printf \'{"fetch_failed": "x"}\\n\' >> "$out"')
def reviewed_step(allow: ALLOW, denies: DENIES, prompt: PROMPT, posts: POSTS, history: HISTORY_OK)
  review_step(allow: allow, denies: denies).sub("        with:\n", "        with:\n          prompt: \"#{prompt}\"\n") + history + posts
end
REVIEWED = ->(allow, denies) { job(reviewed_step(allow: allow, denies: denies) + INLINE, perms: ['contents: read', 'statuses: write']) }

# and the silent job must NOT be reported — otherwise the control becomes noise and gets muted.
MIXED = <<~YML
  jobs:
    claude-review:
      permissions:
        contents: read
        statuses: write
      steps:
  #{reviewed_step.gsub(/^/, '  ')}#{INLINE.gsub(/^/, '  ')}  lint:
      permissions:
        contents: read
      steps:
  #{NOTHING.gsub(/^/, '  ')}
YML


CASES = {
  'inline + permission declared' => [REVIEWED.call(ALLOW, DENIES), 0, /OK/],
  'inline + permission ABSENT (the shipped defect)' => [job(review_step + INLINE, perms: ['contents: read']), 1, /does not declare statuses: write/],
  'inline + NO permissions block' => [job(review_step + INLINE, perms: []), 1, /declares no permissions block/],
  'a silent job alongside a writer is NOT reported (negative control)' => [MIXED, 0, /OK: 1 status-writing job/],
  # THE FIX'S OWN FALSIFIER, from the merged file: a call that has been COMMENTED OUT is not an
  # active one. The naive text match read it as a writer and demanded the permission for disabled
  # code — the guard's defect shape one level down. If the comment-scoping is removed, this fails.
  'a COMMENTED-OUT status call is not a writer' => [job(COMMENTED_OUT, perms: ['contents: read']), 1, /detector did not match/],
  'a real call after an INDENTED comment is still a writer' => [job(INDENTED_COMMENT + INLINE, perms: ['contents: read']), 1, /does not declare statuses: write/],
  # THE ANCHOR-BOUNDARY CASE, and the fixture that makes it discriminating. The cases above put a
  # comment ABOVE the call, which cannot separate the fix from a looser filter: the call's own line
  # contains no '#', so both keep it. A BLOCK scalar (run: |) preserves a trailing comment — a
  # PLAIN scalar (run: cmd # note) has it stripped by the YAML parser, so it never reaches the
  # matcher at all. The input that distinguishes them is therefore a command with a trailing
  # comment inside a block scalar: `start_with?('#')` keeps it, `include?('#')` drops it and the
  # writer disappears. Verified: under the loose filter this case fails.
  'a live call with a TRAILING comment in a BLOCK scalar is still a writer' => [job(BLOCK_TRAILING_COMMENT, perms: ['contents: read']), 1, /does not declare statuses: write/],
  # ROW 4 (@ios's, ported): commented out AND the permission declared. The previous version passed
  # this silently — a dead guard satisfied by a permission that no longer guards anything. The
  # wanted behaviour is that it fails loudly instead, so the divergence is pinned rather than
  # left as a behaviour nobody would notice changing.
  'a COMMENTED-OUT call with the permission declared still fails loudly' => [job(COMMENTED_OUT, perms: ['contents: read', 'statuses: write']), 1, /detector did not match/],
  'no status writer anywhere (positive control)' => [job(NOTHING, perms: ['contents: read']).sub(/claude-review/, 'lint'), 1, /detector did not match/],
  # THE SCOPE CLAIM, AS A CASE. If a future editor narrows the detector, or widens the scope
  # note without widening the detector, this pair stops producing two DIFFERENT messages.
  'script-invoked + permission ABSENT -> REFUSED, not certified' => [job(SCRIPT, perms: ['contents: read']), 1, /detector did not match/],
  'script-invoked + permission declared -> still REFUSED (scope, not a pass)' => [job(SCRIPT, perms: ['contents: read', 'statuses: write']), 1, /detector did not match/],

  # THE TOOL SURFACE. Each of these is the mutation a future editor would plausibly make; each
  # must fail, or the deny list is decoration.
  'a MISSING deny list is refused' => [REVIEWED.call(ALLOW, nil), 1, /declares no --disallowedTools/],
  'a deny list missing ONE path is refused' => [REVIEWED.call(ALLOW, 'Read(.git/**),Bash(cat:*)'), 1, /missing Read\(\/\/proc/],
  'a deny list missing the cat deny is refused' => [REVIEWED.call(ALLOW, 'Read(.git/**),Read(//proc/**)'), 1, /missing Bash\(cat:\*\)/],
  # Reader-shaped allows can no longer survive the exact match; these are kept as inputs
  # proving the exact match is what refuses them.
  'an open Read allow re-opens arbitrary paths and is refused' => [REVIEWED.call('Read,Bash(gh pr view:*)', DENIES), 1, /must be exactly/],
  'a wildcard Read allow is refused' => [REVIEWED.call('Read(**),Bash(gh pr view:*)', DENIES), 1, /must be exactly/],
  'a cat allow is refused' => [REVIEWED.call('Bash(cat:*),Bash(gh pr view:*)', DENIES), 1, /must be exactly/],
  'a MISSING allow line is refused (nothing to read, so no claim)' => [REVIEWED.call(nil, DENIES), 1, /no --allowedTools/],
  # THE PUBLISHING READERS. These take a file argument, so each is a way to post a token.
  'a gh pr comment allow is refused (--body-file posts any path)' => [job(reviewed_step(allow: ALLOW + ',Bash(gh pr comment:*)') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'a gh api graphql allow is refused (-F body=@path, and GraphQL mutates)' => [job(reviewed_step(allow: ALLOW + ',Bash(gh api graphql:*)') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'a gh api GET allow is refused (-F x=@path reads files)' => [job(reviewed_step(allow: ALLOW + ',Bash(gh api --method GET:*)') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'a git diff allow is refused (--no-index reads any path)' => [job(reviewed_step(allow: ALLOW + ',Bash(git diff:*)') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  # THE HANDOFF. A prompt that sends the model back to the API, or has it post its own summary,
  # reintroduces the reader the allow list just closed.
  'a prompt that does not name the saved diff is refused' => [job(reviewed_step(prompt: 'Post $RUNNER_TEMP/claude-review-history.json and $RUNNER_TEMP/claude-review-summary.md') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /does not name the saved change set/],
  'a prompt that does not name the saved history is refused' => [job(reviewed_step(prompt: 'Read $RUNNER_TEMP/claude-review.diff, post $RUNNER_TEMP/claude-review-summary.md') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /does not name the saved review history/],
  'a prompt that does not direct the summary into a file is refused' => [job(reviewed_step(prompt: 'Read $RUNNER_TEMP/claude-review.diff and $RUNNER_TEMP/claude-review-history.json') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /does not direct the summary into a file/],
  'a prompt that posts its own summary is refused' => [job(reviewed_step(prompt: PROMPT + ' Then gh pr comment it.') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /still tells the model to post its own summary/],
  'no step posting the summary file is refused (the summary would be lost)' => [job(reviewed_step(posts: '') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /no step outside the model posts the summary file/],
  # THE MODEL CANNOT EXPAND A SHELL VARIABLE. `$RUNNER_TEMP/...` in a prompt is a literal
  # directory name the model's Read and Write fail on, so the paths must be Actions-resolved.
  'a prompt using unexpanded $RUNNER_TEMP is refused' => [job(reviewed_step(prompt: PROMPT.gsub(TEMP, '${RUNNER_TEMP}')) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /unexpanded \$RUNNER_TEMP|does not give the model a resolved path/],
  'a prompt with only one path resolved is refused' => [job(reviewed_step(prompt: PROMPT.sub("#{TEMP}/claude-review-summary.md", '$RUNNER_TEMP/review-out/claude-review-summary.md')) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /unexpanded \$RUNNER_TEMP|does not give the model a resolved path/],
  # WRITE GRANTS USE THE EDIT FORM: Write alone was refused on run 50024970060. The guard
  # compares the whole allow list to one exact expected string, so any other write rule,
  # scope, or order fails.
  'a Write allow in place of the Edit rule is refused' => [job(reviewed_step(allow: ALLOW.sub('Edit(/${{ runner.temp }}/review-out/**)', 'Write(/${{ runner.temp }}/review-out/**)'), denies: DENIES) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'an Edit scope naming another directory is refused' => [job(reviewed_step(allow: ALLOW.sub('Edit(/${{ runner.temp }}/review-out/**)', 'Edit(/${{ runner.temp }}/other/**)'), denies: DENIES) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'a second, wider Edit rule hiding in the list is refused' => [job(reviewed_step(allow: ALLOW + ',Edit(//**)', denies: DENIES) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'a MultiEdit allow hiding in the list is refused' => [job(reviewed_step(allow: ALLOW + ',MultiEdit(//**)', denies: DENIES) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'a bare Edit entry (no scope) is refused' => [job(reviewed_step(allow: ALLOW + ',Edit', denies: DENIES) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  'a reordered list is refused (the guard is updated on purpose)' => [job(reviewed_step(allow: ALLOW.split(',').rotate.join(','), denies: DENIES) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /must be exactly/],
  # ADD-DIR: the working-directory check runs before the permission rules, so a file outside every
  # declared directory is denied whatever the allow list says — how PR 207 silently reviewed nothing.
  'a missing --add-dir is refused' => [job(reviewed_step(allow: ALLOW, denies: DENIES).sub(/^\s+--add-dir.*\n/, '') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /declares no --add-dir/],
  'an --add-dir naming another directory is refused' => [job(reviewed_step(allow: ALLOW, denies: DENIES).sub("--add-dir #{TEMP_DIR}/review-out", "--add-dir #{TEMP_DIR}/other") + INLINE, perms: ['contents: read', 'statuses: write']), 1, /does not name the directory the review files live in/],
  'a prompt pointing at a file in the temp ROOT is refused' => [job(reviewed_step(prompt: PROMPT.sub("#{TEMP}/claude-review.diff", '${{ runner.temp }}/claude-review.diff')) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /temp root/],
  # WRITE: planting an executable in .git is code execution on the next git command.
  'a deny list missing Write(.git/**) is refused' => [job(reviewed_step(denies: DENIES.sub(',Write(.git/**)', '')) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /missing Write\(\.git/],
  'a deny list missing Edit(.git/**) is refused' => [job(reviewed_step(denies: DENIES.sub(',Edit(.git/**)', '')) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /missing Edit\(\.git/],
  'an unscoped Write allow is refused (a review could edit the tree it reads)' => [job(reviewed_step(allow: 'Write,Bash(gh pr view:*)') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /grants Write unscoped/],
  'a Write scoped outside the runner temp dir is refused' => [job(reviewed_step(allow: 'Write(${{ github.workspace }}/**),Bash(gh pr view:*)') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /scopes Write to/],
  # THE WIDENING. A write anywhere in the temp dir is code execution the moment a later step runs
  # a script from there — which core's workflow does. The scope must name a subdirectory.
  'a Write scoped to the whole temp dir is refused' => [job(reviewed_step(allow: 'Write(/${{ runner.temp }}/**),Bash(gh pr view:*)') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /is the whole temp dir/],
  # THE BACKSTOP. Every other assertion is a claim that the model cannot read a credential; these
  # are the ones that still hold if that claim is wrong.
  'a history fetch that swallows failure is refused (a partial file looks complete)' => [job(reviewed_step(history: HISTORY) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /failed history fetch is swallowed/],
  # THE POSTING STEP, after the token filter was removed. These are what remains of its contract:
  # the summary is posted from the file the step was handed; a prompt must not offer a write the
  # scope denies; and the inline re-read must not come back without the filter that read it.
  'a posting step that posts a literal path instead of the file is refused' => [job(reviewed_step(posts: POSTS.sub('--body-file "$body"', '--body-file /tmp/other.md')) + INLINE, perms: ['contents: read', 'statuses: write']), 1, /does not post the summary file by variable/],
  'a posting step that fetches inline comments nothing reads is refused' => [job(reviewed_step(posts: POSTS + "          NEW_INLINE=\"$RUNNER_TEMP/claude-review-inline.json\"\n") + INLINE, perms: ['contents: read', 'statuses: write']), 1, /still fetches inline comments/],
  'a prompt that offers a write under the temp dir is refused' => [job(reviewed_step(prompt: PROMPT + ' Use Write only for files under ${{ runner.temp }}.') + INLINE, perms: ['contents: read', 'statuses: write']), 1, /tells the model to write under the temp dir/],
  # The detector's own positive control: no review step means it verified nothing, and must say so
  # rather than pass on a workflow that no longer has the step it is describing.
  'no review step at all is refused (detector matched nothing)' => [job(INLINE, perms: ['contents: read', 'statuses: write']), 1, /tool-surface detector matched nothing/]
}.freeze

failures = []
CASES.each do |name, (wf, want_status, want_msg)|
  status, out = run_check(wf)
  if status != want_status || !out.match?(want_msg)
    failures << "#{name}\n    want status=#{want_status} msg=#{want_msg.inspect}\n    got  status=#{status} out=#{out.strip.lines.last}"
  end
end

if failures.empty?
  puts "OK: #{CASES.size}/#{CASES.size} cases, including the scope claim as a failing pair"
  exit 0
else
  puts "FAIL: #{failures.size}/#{CASES.size} cases"
  failures.each { |f| puts "  - #{f}" }
  exit 1
end
