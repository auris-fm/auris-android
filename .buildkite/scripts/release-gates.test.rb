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
check('found control scripts to gate on') { controls.size >= 5 }

# Which job runs each control, in each workflow.
runner_of = lambda do |wf, script|
  wf.fetch('jobs').select do |_name, job|
    Array(job['steps']).any? { |s| s['run'].to_s.include?(script) }
  end.keys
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

# The Sentry-mapping warning must not fire when the upload WILL happen. The lane
# exports SENTRY_AUTH_TOKEN/SENTRY_ORG/SENTRY_PROJECT and both the plugin and
# sentry-cli read those, but the warning checked only the Gradle property
# `sentryAndroidProject` -- so build 117 printed it while the uploads ran
# (they failed on DNS, which is a different defect). The println lives in the
# app, automotive and wear scripts; every one of them must check the
# environment FIRST and only warn when neither source is present.
# Each module's warning must be a GUARDED println matching the upload's own
# decision. The upload runs only when shouldUploadDebugFiles is true, which
# requires CI -- so the guard must read the SAME condition (root publishes it
# as project.extra["aurisSentryUpload"] from applyCommonSentryConfiguration,
# applied before module scripts run), plus all three SENTRY_* inputs. One
# regex per module over the guarded println: moving the println outside the
# guard, dropping an env input, or dropping the CI term fails by name.
MODULE_PROPERTIES = {
  'app' => 'sentryAndroidProject',
  'automotive' => 'sentryAutomotiveProject',
  'wear' => 'sentryWearProject',
}.freeze
root_body = File.read(File.join(ROOT, 'build.gradle.kts'))
check('root publishes aurisSentryUpload from shouldUploadDebugFiles (CI-gated)') do
  !root_body.match(/val shouldUploadDebugFiles = System\.getenv\(\)\["CI"\]\.toBoolean\(\)[\s\S]*?project\.extra\["aurisSentryUpload"\] = shouldUploadDebugFiles/).nil?
end
MODULE_PROPERTIES.each do |mod, prop|
  body = File.read(File.join(ROOT, mod, 'build.gradle.kts'))
  guarded = %r{val sentryWired = project\.extra\["aurisSentryUpload"\] == true &&\n\s*!System\.getenv\("SENTRY_AUTH_TOKEN"\)\.isNullOrBlank\(\) &&\n\s*!System\.getenv\("SENTRY_ORG"\)\.isNullOrBlank\(\) &&\n\s*!System\.getenv\("SENTRY_PROJECT"\)\.isNullOrBlank\(\)\n\s*if \(!sentryWired && project\.findProperty\("#{prop}"\)\?\.toString\(\)\.isNullOrBlank\(\)\) \{\n\s*println\("WARNING: Sentry configuration not found\.}
  check("#{mod}: the Sentry warning is guarded by the upload condition (CI + env triple) for #{prop}") do
    !guarded.match(body).nil?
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
