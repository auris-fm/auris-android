#!/usr/bin/env ruby
# The read-back check @spec adopted as the fifth: every job that writes a commit status must
# DECLARE statuses: write, because GitHub sets absent permissions to `none` and a rejected
# write fails the job.
#
# The defect is CROSS-ARTIFACT: neither the step nor the permissions block shows it alone,
# only their relationship does. So this asserts the relationship.
#
# The PRIMARY repair is the positive control below, not a wider pattern. A text-keyed
# detector is exactly as strong as the stability of the text it keys on — widening amplifies
# the detector without making it honest, and a widened pattern verified against no real file
# is the same inert shape in a new costume. What makes it honest is asserting that the
# detector MATCHED, so an unmatched pattern is a loud failure instead of a silent pass.
#
# Scope note: this keys on an INLINE `.../statuses/...` call, which is this repo's shape.
# A workflow that writes through an invoked script is NOT covered here — see the positive
# control, which reports that as "detector did not match" rather than as a pass. That is
# deliberate: claiming coverage of a shape this does not read would be worse than the gap.
require 'yaml'

path = ARGV[0] || '.github/workflows/claude-code-review.yml'
d = YAML.load_file(path)
fails = []
matched = 0

# A `run:` body is raw text that INCLUDES its own shell comments, so matching `/statuses/`
# anywhere in it makes a step that merely MENTIONS the endpoint satisfy the detector. Measured
# on the merged file: a commented-out call
#
#     # gh api "repos/${REPOSITORY}/statuses/${HEAD_SHA}" -f state=success
#
# was read as an ACTIVE one, so a job would be required to declare `statuses: write` for code
# that does nothing. That is the guard's own defect shape one level down — a disabled call read
# as an enabled one — so the detector accepts only a line that IS A COMMAND.
#
# This is not a YAML parse and not a trade between the two directions: it narrows the accepted
# shape to the shape this repo actually uses, distinguishing command from comment inside a
# string the parser has already handed us.
def writes_status?(run)
  run.to_s.lines.any? do |line|
    stripped = line.sub(/\A\s+/, '')
    !stripped.start_with?('#') && stripped.include?('/statuses/')
  end
end

(d['jobs'] || {}).each do |name, job|
  writes = (job['steps'] || []).any? { |s| writes_status?(s['run']) }
  next unless writes

  matched += 1
  perms = job['permissions']
  if perms.nil?
    fails << "#{name}: writes a status but declares no permissions block (defaults apply — verify)"
  elsif perms['statuses'] != 'write'
    fails << "#{name}: writes a status but does not declare statuses: write (has #{perms.inspect})"
  end
end

# The positive control. Without it a detector that matches nothing reports OK — which is how
# the first version of this check, and iOS's, both went inert. It also makes the scope gap
# above honest: a script-written status is refused rather than silently accepted.
if matched.zero?
  puts 'FAIL: no status-writing job detected — the detector did not match, so this check ' \
       'verified nothing. Fix the detector before trusting a pass.'
  exit 1
end

# THE REVIEW MODEL'S TOOL SURFACE, asserted from outside the workflow it guards.
#
# The reviewed-head checkout runs with `persist-credentials: false`, so the job token is not in
# this tree. That flag alone is defence by absence: anything that can read a path can read a
# token from somewhere else — `.git/config` of another checkout, `/proc/<pid>/environ`, or a
# file `cat` is pointed at. The workflow therefore denies those paths outright, and this check
# asserts the deny list is there.
#
# The allow list is checked separately, and read from the allow line ONLY: the deny list
# legitimately names `cat`, so a naive "no cat anywhere" would fail on the very fix it requires.
#
# `persist-credentials: false` is NOT the control and is not asserted here: at this action's pin,
# agent mode runs `git remote set-url` with a token-bearing credential URL after checkout,
# so the token is in `.git/config` while the model runs. What the model is allowed to READ is what
# this check governs.
#
# The WRITE denies are here for a different reason from the read ones: writing `.git/config` or
# `.git/hooks/*` plants code that the next git command in this checkout executes, with the job token
# and the Anthropic key in its environment.
REQUIRED_DENIES = [
  'Read(.git/**)', 'Read(//proc/**)', 'Bash(cat:*)', 'Write(.git/**)', 'Edit(.git/**)'
].freeze

# EVERY ONE OF THESE TAKES A FILE ARGUMENT, which means it can be pointed at a token. Three of them
# can also PUBLISH what they read: `gh pr comment --body-file .git/config` posts the file as a
# comment on a public repo, and `gh api graphql -F body=@.git/config` reads a file into a variable
# where GraphQL mutations can post it. `gh pr view` and `gh pr diff` take no file input and stay.
FORBIDDEN_ALLOWS = {
  /Bash\(gh pr comment/ => 'gh pr comment takes --body-file, so it can post any readable file',
  /Bash\(gh api/ => 'gh api takes --input/-F key=@path, so it can read any file (and GraphQL can post it)',
  /Bash\(git diff/ => 'git diff --no-index reads any file, and a prefix deny is bypassed by reordering flags',
  /\bRead\b/ => 'a Read allow re-opens the paths the deny list exists to close',
  /\(cat\b/ => 'cat can address any path'
}.freeze

def claude_args_lines(text)
  text.to_s.lines.map(&:strip)
end

review_job = (d['jobs'] || {}).find do |_, job|
  (job['steps'] || []).any? { |st| st['name'].to_s.include?('Claude Code') || st['uses'].to_s.include?('claude-code-action') }
end

if review_job.nil?
  fails << 'no review step using claude-code-action was found — the tool-surface detector matched nothing'
else
  steps = review_job[1]['steps'] || []
  args = steps.map { |st| st['with'].is_a?(Hash) ? st['with']['claude_args'] : nil }.compact.join("\n")
  if args.empty?
    fails << 'the review step declares no claude_args, so its tool surface is unrestricted by this file'
  else
    allow_line = claude_args_lines(args).find { |l| l.start_with?('--allowedTools') }
    deny_line = claude_args_lines(args).find { |l| l.start_with?('--disallowedTools') }

    if allow_line.nil?
      fails << 'the review step declares no --allowedTools line, so the allow list cannot be read'
    else
      # A `Read` allow (of any shape) re-opens arbitrary paths; a `cat` allow does too.
      FORBIDDEN_ALLOWS.each do |pattern, why|
        fails << "the allow list still permits a file reader — #{why}: #{allow_line}" if allow_line.match?(pattern)
      end
    end

    # THE FILES ARE THE HANDOFF. A prompt that tells the model to fetch the history itself, or to
    # post its own summary, reintroduces the reader the allow list just closed.
    prompt = steps.map { |st| st['with'].is_a?(Hash) ? st['with']['prompt'] : nil }.compact.join("\n")
    fails << 'the review prompt does not name the saved change set' unless prompt.include?('claude-review.diff')
    fails << 'the review prompt does not name the saved review history' unless prompt.include?('claude-review-history.json')
    fails << 'the review prompt does not direct the summary into a file' unless prompt.include?('claude-review-summary.md')
    fails << 'the prompt still tells the model to post its own summary' if prompt.match?(/gh pr comment/)

    # THE PATHS MUST BE RESOLVED FOR THE MODEL. The prompt is plain text and the model has no shell
    # to expand a variable in, so `$RUNNER_TEMP/...` names a literal directory that does not exist:
    # its Read and Write fail, or land somewhere unintended. `${{ runner.temp }}` is interpolated by
    # Actions before the model ever sees it.
    if prompt.match?(/\$RUNNER_TEMP/)
      fails << 'the review prompt hands the model an unexpanded $RUNNER_TEMP, which it cannot resolve'
    end
    %w[claude-review.diff claude-review-history.json claude-review-summary.md].each do |name|
      next if prompt.match?(/\$\{\{\s*runner\.temp\s*\}\}\/#{Regexp.escape(name)}/)

      fails << "the review prompt does not give the model a resolved path for #{name}"
    end

    # WRITE MUST BE SCOPED. An unscoped Write lets a review edit the checkout it is reviewing, and
    # `acceptEdits` in tag mode auto-allows that; the scope is what keeps it to the summary file.
    write_allow = allow_line.to_s[/Write\(([^)]*)\)/, 1] if allow_line
    if allow_line && allow_line.match?(/Write(?:,|"|$)/) && write_allow.nil?
      fails << 'the allow list grants Write unscoped, so a review can edit the checkout it is reading'
    elsif write_allow && !write_allow.include?('runner.temp')
      fails << "the allow list scopes Write to #{write_allow}, which is not the runner temp dir"
    elsif write_allow && !write_allow.start_with?('/', '//')
      # A RULE STARTING WITH ONE SLASH IS RELATIVE TO THE SETTINGS FILE. `runner.temp` is already
      # absolute, so `Write(${{ runner.temp }}/**)` expands to a single-slash path that is read as
      # relative and matches nothing: the summary write falls through to "ask", and headless mode
      # denies that, so the model cannot write its summary at all. `//` is the filesystem root —
      # the same reason Read(//proc/**) is spelled that way.
      fails << "the Write scope #{write_allow} has no filesystem-root slash, so it matches nothing"
    end

    posting = steps.find do |st|
      run = st['run'].to_s
      run.include?('claude-review-summary.md') && run.include?('--body-file')
    end
    if posting.nil?
      fails << 'no step outside the model posts the summary file'
    else
      # THE BACKSTOP. Everything above is a claim that the model cannot read a credential. This is
      # the one assertion that still holds if that claim is wrong: text the model wrote is scanned
      # for credential shapes before it becomes a public comment. It must grep before it posts, and
      # it must fail rather than warn — a warning leaves the comment up.
      run = posting['run'].to_s
      shapes = run[/SHAPES=\(([\s\S]*?)\n\s*\)/, 1]
      if shapes.nil?
        fails << 'the posting step does not scan the summary for credential shapes'
      else
        # THE PATTERNS IT MUST COVER, in their split spelling (the halves keep this file out of its
        # own scan).
        %w[gh''s_ gh''p_ gh''o_ github''_pat_].each do |shape|
          next if shapes.include?(shape)

          fails << "the credential scan does not cover #{shape.gsub("''", '')} tokens"
        end
        # A SHAPE, NOT A BARE WORD: a review of this PR discusses the credential URL, and a bare
        # the bare user name would fail every such review.
        unless shapes.match?(/x-access-''token:\[\^@/)
          fails << 'the credential-URL shape is bare, so it matches ordinary prose about credentials'
        end
      end

      # LABELS, NEVER MATCHED TEXT. Actions logs are public, so echoing what matched publishes the
      # credential the step just refused to post — the first version did exactly that under a
      # comment claiming "named, not valued".
      if run.match?(/grep\s+-Eo\s+"?\$\{?(PATTERNS|pattern)\b/) && !run.include?('wc -l')
        fails << 'the credential scan echoes the matched text, which publishes it in a public log'
      end
      fails << 'the credential scan prints matched values instead of labels' if run.include?('sort -u | sed')

      # FAIL CLOSED: a failed fetch leaves an empty file that passes the scan, so the one path this
      # step cannot otherwise cover was silently unexamined.
      if run.match?(/>\s*"\$NEW_INLINE"\s*\|\|\s*true/)
        fails << 'a failed inline-comment fetch is swallowed, so the scan silently examines nothing'
      end

      # A REAL COMMAND, not the word in a comment: the step's own prose mentions `gh pr comment`.
      fails << 'the posting step posts nothing, so the summary never reaches the PR' unless run.match?(/^\s*gh pr comment\s+"\$/)

      # ORDER: the grep that decides must come before the post. Anchored on the grep, not on the
      # word PATTERNS — an earlier version read its position in its own explanatory comment.
      scan_at = run.index(/grep\s+-Eo\s+"?\$pattern/)
      post_at = run.rindex(/^\s*gh pr comment/)
      if scan_at && post_at && scan_at > post_at
        fails << 'the posting step scans AFTER it posts, which cannot prevent anything'
      end

      fails << 'the posting step warns instead of failing when a credential is found' unless run.include?('exit 1')
      # Inline comments are posted by the model through the MCP tool, so a step cannot filter them
      # on the way out. They must at least be re-read, or the only route left is unexamined.
      fails << 'the posting step does not re-read the run\'s inline comments' unless run.include?('claude-review-inline.json')
    end

    # A HISTORY FETCH THAT FAILS MUST SAY SO IN THE FILE. `|| true` leaves a partial file that
    # looks complete, and a review then reports full coverage over a truncated history.
    history = steps.find { |st| st['run'].to_s.include?('claude-review-history.json') && st['run'].to_s.include?('gh api') }
    if history
      hrun = history['run'].to_s
      fails << 'a failed history fetch is swallowed, so a partial file looks complete' unless hrun.include?('fetch_failed')
    end

    if deny_line.nil?
      fails << 'the review step declares no --disallowedTools line, so the model may read any path'
    else
      REQUIRED_DENIES.each do |deny|
        fails << "the deny list is missing #{deny}" unless deny_line.include?(deny)
      end
    end
  end
end

if fails.empty?
  puts "OK: #{matched} status-writing job(s) found, and all declare statuses: write; " \
       "the review model takes no file argument, is handed the change set and history as " \
       "files, and denies #{REQUIRED_DENIES.join(', ')}"
  exit 0
else
  fails.each { |f| puts "FAIL: #{f}" }
  exit 1
end
