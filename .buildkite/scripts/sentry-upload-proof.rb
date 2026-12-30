#!/usr/bin/env ruby
# Sentry-upload proof gate. Usage: sentry-upload-proof.rb <gradle-log>
#
# The Sentry gradle plugin surfaces upload failures inside its tasks without
# failing them (build 139: both uploads died while the step passed).
# sentry-cli's own output is the proof; the plugin's exit code is not.
#
# This gate reads the gradle log captured by the release command and fails
# unless each of the two upload tasks ran (not SKIPPED, section present) and
# its section shows sentry-cli's own success outcome with no failure markers.
# Nothing about the BUILD's success or failure is echoed here: this gate only
# ever talks about the two upload sections it audited.
REQUIRED_TASKS = %w[
  :app:sentryUploadSourceBundleRelease
  :app:uploadSentryProguardMappingsRelease
].freeze

# sentry-cli's own CONCLUSIVE outcomes. A per-file progress line ("> Uploaded
# N missing debug information files") is NOT proof: build 139's mapping task
# printed one and then died silently. Only these prove the upload finished:
# "Nothing to upload, all files are on the server", or "File upload complete:"
# followed by an UPLOADED line. The "> " prefixes are sentry-cli's own.
NOTHING_TO_UPLOAD = /Nothing to upload, all files are on the server/.freeze
UPLOAD_COMPLETE = /File upload complete:/.freeze
UPLOADED_LINE = /^\s*UPLOADED \S+/.freeze

# Dropped-link and CLI failure signatures. Any one of these in a section is
# fatal even if a success marker is also present (the success of one file does
# not excuse an error later in the same section). Anchored at the start of the
# line, against real build-139 sentry-cli output: "error: API request
# failed" followed by "Caused by: [6] Couldn't resolve host name (...)" --
# note there is NO "curl:" line in the real output.
FAILURE_MARKERS = [
  # The real build-139 failure text: "error: API request failed" followed by
  # "Caused by: [6] Couldn't resolve host name (...)".
  /error: API request failed/,
  /^\s*Caused by:/,
  /^\s*>?\s*curl: \(\d+\)/,
  /Could not resolve host/i,
  /SSL_ERROR_SYSCALL/,
  /error sending request/i,
  /\[sentry\].*error/i,
  /sentry-cli reported an error/i,
  /Failed to upload/i,
].freeze

def main(args)
  log_path = args.first
  abort 'usage: sentry-upload-proof.rb <gradle-log>' if log_path.nil?
  abort "gradle log not found: #{log_path}" unless File.file?(log_path)

  # Section boundaries: a task's lines run until the next "> Task" line or the
  # final "BUILD" summary. Only the exact task names above count; a task
  # header carrying an annotation (SKIPPED, FROM-CACHE) still starts a section
  # but the annotation is checked below.
  header = /^> Task (:\S+?)(?:\s+(\S+))?$/
  ansi = /\e\[[0-9;]*[A-Za-z]/
  sections = {}
  current = nil
  File.foreach(log_path) do |line|
    # A PTY run keeps ANSI escapes on gradle's task headers; strip them so the
    # section boundaries parse either way (a piped run is already plain).
    line = line.gsub(ansi, '')
    if (m = line.match(header))
      current = m[1]
      sections[current] = { annotation: m[2], body: +'', present: true }
    elsif line.start_with?('BUILD ')
      current = nil
    elsif current
      sections[current][:body] << line
    end
  end

  failures = []
  REQUIRED_TASKS.each do |task|
    section = sections[task]
    if section.nil?
      failures << "#{task}: section missing from the log -- the task did not run, so there is no proof"
      next
    end
    if section[:annotation]
      failures << "#{task}: ran as #{section[:annotation].inspect} -- a skipped/cached task proves nothing"
      next
    end
    body = section[:body]
    marker_failure = FAILURE_MARKERS.find { |re| re.match(body) }
    if marker_failure
      line = body.lines.find { |l| marker_failure.match(l) }.to_s.strip
      failures << "#{task}: failed (#{line})"
      next
    end
    has_nothing = NOTHING_TO_UPLOAD.match?(body)
    has_complete = UPLOAD_COMPLETE.match?(body) && body.lines.any? { |l| UPLOADED_LINE.match?(l) }
    unless has_nothing || has_complete
      failures << "#{task}: no completion outcome in its section (need sentry-cli's own \"Nothing to upload\" or \"File upload complete:\" + UPLOADED line; a progress \"Uploaded N missing\" line proves nothing)"
    end
  end

  if failures.empty?
    REQUIRED_TASKS.each { |t| puts "PROOF ok: #{t} -- upload proven by sentry-cli's own output" }
    exit 0
  end
  warn 'FAIL: Sentry upload proof failed -- the release step will not certify this build:'
  failures.each { |f| warn "  - #{f}" }
  exit 1
end

main(ARGV)
