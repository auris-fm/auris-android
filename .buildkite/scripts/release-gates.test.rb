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
# Each module's warning must be a GUARDED println matching THIS module's own
# property, with all three environment inputs checked -- matched as ONE regex
# over the whole condition, so moving the println outside the guard or dropping
# an env input fails by name. The property names differ per module (app uses
# sentryAndroidProject; automotive and wear have their own).
MODULE_PROPERTIES = {
  'app' => 'sentryAndroidProject',
  'automotive' => 'sentryAutomotiveProject',
  'wear' => 'sentryWearProject',
}.freeze
MODULE_PROPERTIES.each do |mod, prop|
  body = File.read(File.join(ROOT, mod, 'build.gradle.kts'))
  # ONE regex over the guarded println: env-first guard naming this module's
  # own property, with the println immediately inside the braces -- so moving
  # the warning outside the guard, dropping an env input, or losing the
  # property fallback each fails this check by name.
  guarded = %r{if \(!sentryWired && project\.findProperty\("#{prop}"\)\?\.toString\(\)\.isNullOrBlank\(\)\) \{\n\s*println\("WARNING: Sentry configuration not found\.}
  check("#{mod}: the Sentry warning is the env-guarded println for #{prop} with all three inputs") do
    !guarded.match(body).nil? &&
      %w[SENTRY_AUTH_TOKEN SENTRY_ORG SENTRY_PROJECT].all? { |v| body.include?("System.getenv(\"#{v}\")") }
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
puts "      dangling: #{dangling.join(', ')}" unless dangling.empty?

puts "#{PASS[0]} passed, #{FAIL[0]} failed"
exit(FAIL[0].zero? ? 0 : 1)
