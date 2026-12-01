#!/bin/bash
# Controls for the Robolectric android-all cache. Two claims, one control each:
#
#   1. The key changes when either input that decides WHICH jar is needed changes.
#   2. The cached directory is the one Robolectric actually reads.
#   3. EVERY job that runs the voice suite -- Actions workflow or Buildkite pipeline --
#      carries that cache or its hosted equivalent (the seed script), so no copy of the
#      suite runs unseeded and a Maven outage fails it.
#
# The PR-test pipeline now lives on Buildkite hosted Linux (.buildkite/pipeline.hosted.yml),
# where agents are ephemeral: there is no cross-run cache to key, so the hosted equivalent
# of "the cache is in place" is "the seed script runs before the suite, every time". The
# release workflow keeps its Actions cache and is still held to the ORIGINAL controls.
#
# The seed step and its save-on-failure behaviour are controlled by robolectric-seed.test.sh;
# this file owns the KEY, the PATH and the COVERAGE.
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
# Every Actions workflow with a job that runs the voice suite, found from disk: naming one
# file here is how the release workflow's copy went uncached in the first place.
WFS="$(grep -rl ':modules:services:voice:testDebugUnitTest' "$DIR/.github/workflows" | sort)"
# And every Buildkite pipeline that does.
# The suite can live inline in the YAML or in a step script it calls (hosted-voice-tests.sh):
# a pipeline that only calls the script still carries the voice gate.
BK="$(grep -rlE ':modules:services:voice:testDebugUnitTest|hosted-voice-tests\.sh' "$DIR/.buildkite" --include='*.yml' --include='*.yaml' | sort)"
if [ -z "$BK" ]; then echo "FAIL: nothing runs the voice suite on Buildkite"; exit 1; fi
# Since PR 155 the PR checks run on Buildkite hosted; the release workflow must NOT
# re-run the voice suite on Actions -- that would be a duplicate of what the hosted
# pipeline already runs on the same commit (main push included).
if [ -n "$WFS" ]; then
  echo "FAIL: Actions workflows still run the voice suite; it moved to Buildkite hosted:"
  printf '  %s\n' $WFS
  exit 1
fi
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (exit $3 want $2)"; fi
}

command -v ruby >/dev/null 2>&1 || { echo "FAIL: ruby required"; exit 1; }

# ---- ACTIONS WORKFLOWS: the original controls (cache key, cached path, single fetch) ----

# 1. THE KEY IS INPUT-DERIVED, and it responds to EACH input separately.
#    Asserting only "contains hashFiles" would pass for a key that hashes one file and ignores
#    the other, so this evaluates the expression against modified copies of both inputs.
cat > /tmp/rc-key.rb <<'RUBY'
  wf = YAML.load_file(ARGV[0])
  step = wf["jobs"]["voice-unit-tests"]["steps"].find { |s| (s["uses"] || "").include?("actions/cache") }
  abort "no actions/cache step in voice-unit-tests" unless step
  key = step["with"]["key"].to_s
  files = key[/hashFiles\(([^)]*)\)/, 1].to_s.scan(/'([^']+)'/).flatten
  abort "key does not hash files: #{key}" if files.empty?
  %w[gradle/libs.versions.toml modules/services/voice/src/test/resources/robolectric.properties].each do |f|
    abort "key ignores #{f}" unless files.include?(f)
  end
  render = ->(contents) { key.sub(/\$\{\{[^}]*\}\}/, Digest::SHA256.hexdigest(contents.join)) }
  base = files.map { |f| File.read(File.join(ARGV[1], f)) }
  baseline = render.call(base)
  files.each_with_index do |f, i|
    changed = base.dup
    changed[i] = changed[i] + "\n# probe\n"
    abort "key did NOT change when #{f} changed" if render.call(changed) == baseline
  end
  puts "key responds to each of #{files.size} inputs"
RUBY
for wf in $WFS; do
  ruby -ryaml -rdigest /tmp/rc-key.rb "$wf" "$DIR" > /tmp/rc-key.out 2>&1
  # NB: capture the exit FIRST — $(basename) in the message would clobber $?
  rc=$?
  check "the cache key changes when either input changes ($(basename "$wf"))" 0 $rc
  sed 's/^/    /' /tmp/rc-key.out
done

# 2. THE CACHED PATH IS THE ONE ROBOLECTRIC READS.
cat > /tmp/rc-path.rb <<'RUBY'
  wf = YAML.load_file(ARGV[0])
  steps = wf["jobs"]["voice-unit-tests"]["steps"]
  cache = steps.find { |s| (s["uses"] || "").include?("actions/cache") }
  path = cache["with"]["path"].to_s
  abort "cached path is not the Maven local repository: #{path}" unless path.include?(".m2/repository")
  abort "cached path is not scoped to org/robolectric: #{path}" unless path.include?("org/robolectric")
  steps.each do |s|
    run = s["run"].to_s
    abort "job overrides maven.repo.local; the cache would miss" if run.include?("maven.repo.local")
  end
  puts "cached path: #{path}"
RUBY
for wf in $WFS; do
  ruby -ryaml /tmp/rc-path.rb "$wf" > /tmp/rc-path.out 2>&1
  rc=$?
  check "the cached path is Robolectric's Maven local repository ($(basename "$wf"))" 0 $rc
  sed 's/^/    /' /tmp/rc-path.out
done

# The repo must not set maven.repo.local anywhere either, or the assertion above is incomplete.
if grep -rn "maven.repo.local" "$DIR/gradle.properties" "$DIR/modules/services/voice/build.gradle.kts" 2>/dev/null | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: the build redirects maven.repo.local"
else
  PASS=$((PASS+1)); echo "ok: the build does not redirect maven.repo.local"
fi

# 3a. ACTIONS: THE ONLY FETCH IS THE SHARED SEED SCRIPT. An inline curl in a workflow would
#     duplicate the coordinate derivation and drift from it; the plain-JUnit job must still
#     carry no cache at all.
cat > /tmp/rc-noprefetch.rb <<'RUBY'
  wf = YAML.load_file(ARGV[0])
  wf["jobs"].each do |name, job|
    (job["steps"] || []).each do |s|
      run = s["run"].to_s
      next if run.include?("robolectric-seed.sh")
      abort "#{name} fetches from Maven outside the seed script" if run.include?("repo1.maven.org")
      if run =~ /(curl|wget)/ && run.include?("android-all")
        abort "#{name} downloads android-all outside the seed script"
      end
    end
  end
  plain = wf["jobs"]["cloud-transport-tests"]
  if plain
    bad = (plain["steps"] || []).select { |s| (s["uses"] || "").include?("actions/cache") }
    abort "cloud-transport-tests carries a Robolectric cache it never uses" unless bad.empty?
  end
RUBY
for wf in $WFS; do
  ruby -ryaml /tmp/rc-noprefetch.rb "$wf" > /tmp/rc-noprefetch.out 2>&1
  rc=$?
  check "the seed script is the only fetch, and the plain-JUnit job has no cache ($(basename "$wf"))" 0 $rc
  sed 's/^/    /' /tmp/rc-noprefetch.out
done

# 3b. ACTIONS COVERAGE: every workflow job that runs the suite carries the cache.
cat > /tmp/rc-coverage.rb <<'RUBY'
  keys = {}
  ARGV.each do |path|
    wf = YAML.load_file(path)
    wf["jobs"].each do |name, job|
      steps = job["steps"] || []
      runs_suite = steps.any? { |s| s["run"].to_s.include?(":modules:services:voice:testDebugUnitTest") }
      next unless runs_suite
      cache = steps.select { |s| (s["uses"] || "").include?("actions/cache") }
      abort "#{File.basename(path)}:#{name} runs the voice suite with NO android-all cache" if cache.empty?
      keys["#{File.basename(path)}:#{name}"] = cache.map { |s| s["with"]["key"].to_s }.uniq
    end
  end
  abort "no job found running the voice suite" if keys.empty?
  abort "cache keys disagree across jobs: #{keys.inspect}" if keys.values.flatten.uniq.size != 1
  abort "a job uses different keys for restore and save: #{keys.inspect}" if keys.values.any? { |v| v.size != 1 }
  puts "#{keys.size} Actions job(s) run the suite, all cached with the same key"
RUBY
ruby -ryaml /tmp/rc-coverage.rb $WFS > /tmp/rc-coverage.out 2>&1
check "every Actions job that runs the voice suite caches android-all, with one key" 0 $?
sed 's/^/    /' /tmp/rc-coverage.out

# ---- BUILDKITE PIPELINE: hosted equivalents of the same claims ----

# 4. THE SEED RUNS BEFORE THE SUITE IN EVERY BUILDKITE VOICE STEP, and the plain-JUnit step
#    carries no seed at all. Ephemeral hosted agents have no cross-run cache, so the seed
#    before the suite IS the cache claim there; a step that reorders (suite first) would
#    turn a Maven outage into a red suite instead of a red seed.
cat > /tmp/rc-bk.rb <<'BK'
  pipe = YAML.load_file(ARGV[0])
  steps = pipe.is_a?(Hash) && pipe["steps"] ? pipe["steps"] : pipe
  voices = []
  plains = []
  steps.each do |s|
    cmd = s.is_a?(Hash) ? s["command"].to_s : s.to_s
    label = s.is_a?(Hash) ? (s["label"] || "?").to_s : "?"
    if cmd.include?(":modules:services:voice:testDebugUnitTest") || cmd.include?("hosted-voice-tests.sh")
      voices << label
      # The seed runs before the suite — inline (task string in the command) or via the step
      # script, which must both seed and run the suite (checked in the script itself below).
      unless cmd.include?("hosted-voice-tests.sh")
        abort "#{label}: no robolectric-seed.sh before the suite" unless cmd.include?("robolectric-seed.sh") && cmd.index("robolectric-seed.sh") < cmd.index(":modules:services:voice:testDebugUnitTest")
        abort "#{label}: fetches android-all outside the seed script" if cmd.include?("repo1.maven.org")
      end
    elsif cmd.include?(":modules:services:repositories:testDebugUnitTest")
      plains << label
      abort "#{label}: plain-JUnit step must not seed or fetch android-all" if cmd.include?("robolectric-seed.sh") || cmd.include?("android-all") || cmd.include?("repo1.maven.org")
    end
  end
  abort "no Buildkite step runs the voice suite" if voices.empty?
  puts "Buildkite: #{voices.size} voice step(s) seed before running, #{plains.size} plain-JUnit step(s) carry no seed"

  # 4b. NO INLINE SHELL IN ANY STEP COMMAND. The docker plugin runs step commands with
  #     /bin/sh -e -c, which is dash on Debian/Ubuntu: bash-only syntax (pipefail, set -o,
  #     pipes) either dies at once or behaves differently. Every command is a single call
  #     of a script under .buildkite/commands/, which carries its own bash shebang.
  steps.each do |s|
    cmd = s.is_a?(Hash) ? s["command"].to_s : s.to_s
    label = s.is_a?(Hash) ? (s["label"] || "?").to_s : "?"
    abort "#{label}: inline shell (pipe/set -o/newline) — move it into a .buildkite/commands/*.sh" if cmd.match?(/pipefail|set -o|\||&&|;|\n/)
    abort "#{label}: command is not a single .buildkite/commands/*.sh call: #{cmd[0,60]}" unless cmd.match?(%r{\A\.buildkite/commands/[A-Za-z0-9._-]+\.sh( |\z)})
  end
  puts "Buildkite: every step command is a single .buildkite/commands/*.sh call"
BK
for pipe in $BK; do
  ruby -ryaml /tmp/rc-bk.rb "$pipe" > /tmp/rc-bk.out 2>&1
  rc=$?
  check "every Buildkite voice step seeds before the suite; plain-JUnit steps carry none ($(basename "$pipe"))" 0 $rc
  sed 's/^/    /' /tmp/rc-bk.out
done

# 5. NO BUILDKITE STEP REDIRECTS MAVEN.LOCAL, and the gradle setup helper does not fetch
#    anything: the SDK comes from the pinned image, not a per-job download. The stock JDK
#    image lacked unzip/shasum and made every step die before Gradle — the image must carry
#    the whole toolchain, and it must be pinned by digest, not by a floating tag.
if grep -rn "maven.repo.local" $BK "$DIR/.buildkite/commands/hosted-gradle.sh" 2>/dev/null | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: the Buildkite pipeline redirects maven.repo.local"
else
  PASS=$((PASS+1)); echo "ok: the Buildkite pipeline does not redirect maven.repo.local"
fi
if grep -E "curl|wget" "$DIR/.buildkite/commands/hosted-gradle.sh" | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: hosted-gradle.sh downloads anything (the image carries the SDK)"
else
  PASS=$((PASS+1)); echo "ok: hosted-gradle.sh downloads nothing"
fi
for pipe in $BK; do
  if grep -E 'image:.*@sha256:[0-9a-f]{64}' "$pipe" | grep -q .; then
    PASS=$((PASS+1)); echo "ok: $(basename "$pipe") pins its image by digest"
  else
    FAIL=$((FAIL+1)); echo "FAIL: $(basename "$pipe") uses a floating image tag"
  fi
  if grep -E 'image:' "$pipe" | grep -v '@sha256:' | grep -q .; then
    FAIL=$((FAIL+1)); echo "FAIL: $(basename "$pipe") has an image without a digest"
  else
    PASS=$((PASS+1)); echo "ok: $(basename "$pipe") has no digest-less image"
  fi
done

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]

# 5b. EVERY GRADLE STEP MOUNTS THE HOSTED CACHE VOLUME. Hosted agents are ephemeral and share
#     egress IPs that Maven Central rate-limits: a job that downloads every dependency each run
#     fails intermittently (build #19's voice step, build #20's transport step). The pipeline
#     declares a cache volume carrying the Gradle home (dependencies, wrapper dists, build
#     cache) and the Robolectric ~/.m2 the seed fills, and every docker step mounts them.
HG="$DIR/.buildkite/commands/hosted-gradle.sh"
# 5c. THE HOSTED MIRROR INIT SCRIPT IS PASSED. Hosted egress IPs get 429s from Maven Central
#     (nativeruntime-dist-compat in builds #19-#21); hosted-gradle.sh must pass the init script
#     that redirects repo.maven.apache.org to Google's mirror, for projects and plugin
#     resolution, and the init script must actually perform the redirect.
[ -f "$DIR/.buildkite/commands/hosted-mirror-init.gradle" ] \
  && grep -q "repo.maven.apache.org" "$DIR/.buildkite/commands/hosted-mirror-init.gradle" \
  && grep -q "maven-central.storage-download.googleapis.com" "$DIR/.buildkite/commands/hosted-mirror-init.gradle"
rc_mirror_file=$?
check "the mirror init script exists and redirects Maven Central" 0 $rc_mirror_file
grep -Eo -- '--init-script [^ ]+' "$HG" | grep -q "hosted-mirror-init.gradle"
rc_mirror_pass=$?
check "hosted-gradle.sh passes the mirror init script" 0 $rc_mirror_pass

# 5d. THE BUILD JVM PRINTS ITS OWN HEAP ARGUMENTS. `--info` does not print the daemon's JVM
#     arguments, so the log had no line proving the -Xmx4g override was live. The init script
#     logs the running JVM's input arguments once, at configuration start, on every build.
grep -q "ManagementFactory.runtimeMXBean.inputArguments" "$DIR/.buildkite/commands/hosted-mirror-init.gradle" \
  && grep -q "inputArguments" "$DIR/.buildkite/commands/hosted-mirror-init.gradle"
rc_jvm_log=$?
check "the init script logs the build JVM's input arguments" 0 $rc_jvm_log

# 5e. THE SEED USES THE MIRROR ON HOSTED. A cold cache's seed fetches its jars
#     straight from Maven Central -- the same rate-limited endpoint builds #19-#21
#     died on. The hosted voice step (which runs the seed) must point it at the
#     mirror; laptops keep the default.
grep -q "ROBOLECTRIC_MAVEN_REPO" "$DIR/.buildkite/commands/hosted-voice-tests.sh" \
  && grep -q "maven-central.storage-download.googleapis.com" "$DIR/.buildkite/commands/hosted-voice-tests.sh"
rc_seed_mirror=$?
check "the hosted voice step points the seed at the mirror" 0 $rc_seed_mirror

# 6. THE HOSTED MEMORY BUDGET FITS THE QUEUE. gradle.properties is tuned for laptops (10 GB
#    Gradle heap, 4 GB Kotlin heap, 8 workers). The hosted queue is a container with a hard
#    cap (linux-medium = 8 GB): asking for more gets the daemon OOM-killed mid-build (build
#    #12's lint step died at 7m51s exactly this way). hosted-gradle.sh must override the
#    heaps and the worker count so the total stays under the queue's memory; laptops keep
#    their gradle.properties untouched.
cat > /tmp/rc-cachevol.rb <<'RUBY'
  pipe = YAML.load_file(ARGV[0])
  steps = pipe["steps"] || []
  cache = pipe["cache"]
  abort "pipeline declares no cache volume" unless cache.is_a?(Hash) && Array(cache["paths"]).any?
  paths = Array(cache["paths"])
  abort "cache volume does not carry the Gradle home" unless paths.any? { |p| p.to_s.end_with?("gradle-cache") }
  abort "cache volume does not carry the Robolectric m2" unless paths.any? { |p| p.to_s.end_with?("m2-cache") }
  steps.each do |s|
    label = (s["label"] || "?").to_s
    next unless (s["command"].to_s.include?("hosted-gradle.sh") || s["command"].to_s.include?("hosted-voice-tests.sh"))
    docker = (s["plugins"] || []).map { |p| p.is_a?(Hash) ? p[("docker#v5.12.0")] : nil }.compact.first || {}
    vols = Array(docker["volumes"]).map(&:to_s)
    abort "#{label}: does not mount the Gradle cache into the container" unless vols.any? { |v| v.include?("/opt/gradle-cache") }
    abort "#{label}: does not mount the M2 cache into the container" unless vols.any? { |v| v.include?("/opt/m2-cache") }
  end
  puts "cache volume declared; every Gradle step mounts Gradle + M2 caches"
RUBY
PIPE="$DIR/.buildkite/pipeline.hosted.yml"
ruby -ryaml /tmp/rc-cachevol.rb "$PIPE" > /tmp/rc-cachevol.out 2>&1
check "every Gradle step mounts the hosted Gradle/M2 cache volume" 0 $?
sed 's/^/    /' /tmp/rc-cachevol.out

QUEUE_GB=0
case "$(grep -A 6 '^agents:' "$DIR/.buildkite/pipeline.hosted.yml" | grep queue)" in
  *linux-small*) QUEUE_GB=4 ;;
  *linux-medium*) QUEUE_GB=8 ;;
  *linux-large*) QUEUE_GB=16 ;;
esac
[ "$QUEUE_GB" -gt 0 ] && PASS=$((PASS+1)) || { FAIL=$((FAIL+1)); echo "FAIL: cannot read the hosted queue from pipeline.hosted.yml"; }
HG="$DIR/.buildkite/commands/hosted-gradle.sh"
GRAD_XMX="$(grep -Eo 'org.gradle.jvmargs=-Xmx[0-9]+g' "$HG" | head -1 | grep -Eo '[0-9]+')"
KOTLIN_XMX="$(grep -Eo 'kotlin.daemon.jvmargs=-Xmx[0-9]+m' "$HG" | head -1 | grep -Eo '[0-9]+')"
WORKERS="$(grep -Eo -- '--max-workers=[0-9]+' "$HG" | head -1 | grep -Eo '[0-9]+')"
# Test-JVM forks count toward the cap too. No build script sets maxHeapSize/maxParallelForks,
# so the Gradle defaults apply: 512m per fork, 1 fork per test task — bounded by the worker
# count. If someone later raises them in a build script, this control must see it.
TEST_XMX_MB=512; FORKS=1
if grep -rn "maxParallelForks" "$DIR" --include='*.gradle.kts' --include='*.kts' 2>/dev/null | grep -v '/build/' | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: a build script sets maxParallelForks — re-account the fork budget in this control"
fi
if grep -rn "maxHeapSize" "$DIR" --include='*.gradle.kts' --include='*.kts' 2>/dev/null | grep -v '/build/' | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: a build script sets maxHeapSize — re-account the fork budget in this control"
fi
if [ -n "$GRAD_XMX" ] && [ -n "$KOTLIN_XMX" ] && [ -n "$WORKERS" ]; then
  PASS=$((PASS+1)); echo "ok: hosted-gradle.sh overrides heaps and workers (gradle ${GRAD_XMX}g, kotlin $((KOTLIN_XMX/1000))g, $WORKERS workers)"
else
  FAIL=$((FAIL+1)); echo "FAIL: hosted-gradle.sh does not size the heaps/workers for the queue (gradle=$GRAD_XMX kotlin=$KOTLIN_XMX workers=$WORKERS)"
fi
if [ -n "$GRAD_XMX" ] && [ -n "$KOTLIN_XMX" ]; then
  TOTAL_GB=$((GRAD_XMX + KOTLIN_XMX / 1000 + WORKERS * TEST_XMX_MB / 1000 * FORKS + 1)) # +1: metaspace and overhead
  if [ "$TOTAL_GB" -lt "$QUEUE_GB" ]; then
    PASS=$((PASS+1)); echo "ok: hosted heaps ($TOTAL_GB GB incl. test forks and overhead) fit the ${QUEUE_GB} GB queue"
  else
    FAIL=$((FAIL+1)); echo "FAIL: hosted heaps ($TOTAL_GB GB incl. overhead) do not fit the ${QUEUE_GB} GB queue"
  fi
fi
