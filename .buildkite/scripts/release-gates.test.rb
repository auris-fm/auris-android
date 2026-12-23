# Controls for the RELEASE GATE GRAPH, not for any one script.
#
# A control that runs in CI but is not in `trigger-release.needs` does not gate
# the release: it reds the PR check list while the pipeline still uploads to
# Play. That is how the Play-API-surface job was first added here, and the same
# mistake is available to every future control. So assert the PAIR -- the job
# that runs a control AND the needs edge that makes it binding -- rather than
# the existence of either alone.
require 'yaml'

PASS = [0]
FAIL = [0]
def check(name, ok = nil)
  ok = yield if block_given?
  if ok
    PASS[0] += 1
    puts "ok: #{name}"
  else
    FAIL[0] += 1
    puts "FAIL: #{name}"
  end
end

ROOT = File.expand_path('../..', __dir__)
WF = File.join(ROOT, '.github/workflows')
release = YAML.load_file(File.join(WF, 'auris-release.yml'), aliases: true)
pr      = YAML.load_file(File.join(WF, 'release-script-controls.yml'), aliases: true)
jobs = release.fetch('jobs')
gate = jobs.fetch('trigger-release')
needs = Array(gate['needs'])

check('trigger-release only fires on main') do
  gate['if'].to_s.include?('refs/heads/main')
end

# Every control script in the repo, discovered from disk so a NEW one cannot be
# forgotten by this suite.
controls = Dir[File.join(ROOT, '.buildkite/scripts/*.test.sh')] +
           Dir[File.join(ROOT, '.buildkite/scripts/*.test.rb')]
# Command controls guard the PR pipeline, not the release upload: they must run on PRs
# (checked below) but the release-gating pair does not apply to them. Discovering them
# here means a NEW command control cannot be added without the PR-run assertion.
command_controls = Dir[File.join(ROOT, '.buildkite/commands/*.test.sh')]
check('found command control scripts to gate on') { command_controls.size >= 1 }
check('found control scripts to gate on') { controls.size >= 5 }

# Which job runs each control, in each workflow.
runner_of = lambda do |wf, script|
  wf.fetch('jobs').select do |_name, job|
    Array(job['steps']).any? { |s| s['run'].to_s.include?(script) }
  end.keys
end

# Command controls: they must run on PRs (the workflow above), which is the whole
# assertion -- their subject is the PR pipeline, not the release upload.
command_controls.sort.each do |path|
  rel = path.sub("#{ROOT}/", '')
  name = File.basename(rel)
  pr_jobs = runner_of.call(pr, rel)
  check("#{name} runs on pull requests") { !pr_jobs.empty? }
end

controls.sort.each do |path|
  rel = path.sub("#{ROOT}/", '')
  name = File.basename(rel)

  # 1. It runs on PRs at all.
  pr_jobs = runner_of.call(pr, rel)
  check("#{name} runs on pull requests") { !pr_jobs.empty? }

  # 2. It runs in the release workflow, and EVERY job that runs it is a
  #    dependency of the trigger. Asserting only (1) would leave a control that
  #    reds the PR but never blocks the upload.
  rel_jobs = runner_of.call(release, rel)
  check("#{name} runs in the release workflow") { !rel_jobs.empty? }
  missing = rel_jobs - needs
  check("#{name} gates the release (needs: #{rel_jobs.join(', ')})") { missing.empty? }
  unless missing.empty?
    puts "      not in trigger-release.needs: #{missing.join(', ')}"
  end
end

# A control's INPUTS must be in the PR workflow's paths filter, or a PR changing
# only that input runs none of these jobs and the breakage surfaces after merge.
# The Play-API control reads Gemfile.lock, so a gem bump has to trigger it.
paths = Array(pr.dig(true, 'pull_request', 'paths'))
check('PR controls run when the gem lock changes') do
  paths.include?('Gemfile.lock') && paths.include?('Gemfile')
end
check('PR controls run when the release scripts change') do
  # .buildkite/** covers scripts, commands AND the hosted pipeline itself.
  paths.include?('.buildkite/**')
end

# The Sentry-mapping warning must not fire when the upload WILL happen, and the
# upload's own inputs must not drift from it. Builds up to 126 show why: the
# lane hands the credentials over in secret.properties while the build looked
# only at environment variables, so every main release printed
#   WARNING: Sentry configuration not found.
# mapping files won't be uploaded" when the module's slug is blank while the
# upload is on. The plugin (io.sentry.android.gradle 6.19.0) reads the token
# from the extension and hands it to the sentry-cli CHILD env only; org/project
# come from the ROOT extra properties or the per-module extension. So the
# values enter the build from ONE file (dependencies.gradle.kts copies them into
# the root extras), and everything -- the extension, the upload decision, and
# each module's warning -- must read that one decision.
root_body = File.read(File.join(ROOT, 'build.gradle.kts'))
deps_body = File.read(File.join(ROOT, 'dependencies.gradle.kts'))

check('dependencies.gradle.kts copies the sentry keys into the root extras') do
  deps_body.include?('set("sentryAuthToken"') && deps_body.include?('set("sentryOrg"')
end

check('root decides the wired state in ONE place and publishes it') do
  !root_body.match(/fun sentryConfigurationState\([\s\S]*?val wired: Boolean/).nil? &&
    root_body.include?('project.extra["aurisSentryWired"] = state.wired') &&
    root_body.include?('project.extra["aurisSentryMissing"] = state.missing')
end

check('the upload decision comes from that state, not a re-derived env check') do
  root_body.include?('val shouldUploadDebugFiles = state.uploadEnabled')
end

# Each module's warning must read the ROOT's answer: re-deriving any part of it
# (the pre-fix bug) is what let the warning and the upload disagree.
MODULE_PROPERTIES = {
  'app' => 'sentryAndroidProject',
  'automotive' => 'sentryAutomotiveProject',
  'wear' => 'sentryWearProject',
}.freeze
MODULE_PROPERTIES.each do |mod, prop|
  body = File.read(File.join(ROOT, mod, 'build.gradle.kts'))
  check("#{mod}: the Sentry warning reads the root's decision") do
    # The module reports the ROOT's missing list and skip reason; it never
    # re-derives the decision from the environment (the pre-fix bug).
    body.include?('project.extra["aurisSentryMissing"] as? List<String>') &&
      body.include?('project.extra["aurisSentrySkipReason"] as? String') &&
      body.include?('"WARNING: Sentry configuration not found (missing: ')
  end
  check("#{mod}: a deliberate skip is reported as skipped, not missing") do
    body.include?('"NOTE: Sentry mapping upload skipped ($skipReason)')
  end
  check("#{mod}: the Sentry warning does not re-derive the env triple") do
    !body.include?('System.getenv("SENTRY_AUTH_TOKEN")') &&
      !body.include?('System.getenv("SENTRY_ORG")')
  end
  check("#{mod}: the warning names its own project slug when that key is missing") do
    body.include?(prop)
  end
end

check('PR controls run when a Gradle script changes') do
  Array(pr.dig(true, 'pull_request', 'paths')).include?('**/build.gradle.kts')
end
check('queue path rule includes Gradle scripts') do
  # The queue scope regex escapes its dots, so look for the escaped form.
  File.read(File.join(WF, 'release-script-controls.yml')).include?('build\\.gradle\\.kts$')
end

# The trigger itself must not depend on a job that does not exist: a typo there
# makes GitHub fail the whole workflow rather than run it.
dangling = needs - jobs.keys
check('every needs entry names a real job') { dangling.empty? }

# The release trigger depends only on the CONTROL jobs: the compile/test jobs it used to
# need moved to Buildkite hosted (PR 155 runs them on main pushes), and re-running them
# on Actions would be duplicate billing for the same commit. If a future control job is
# added it belongs in BOTH the needs list and this expectation.
check('release trigger needs exactly the control jobs') do
  needs.sort == %w[play-api-surface trigger-script-controls]
end
puts "      dangling: #{dangling.join(', ')}" unless dangling.empty?

puts "#{PASS[0]} passed, #{FAIL[0]} failed"
exit(FAIL[0].zero? ? 0 : 1)
