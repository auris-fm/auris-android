  steps = YAML.load_file(ARGV[0], aliases: true)["steps"]
  step = steps.find { |s| (s["label"] || "").to_s == "lint errors (app + dependencies)" }
  abort "no step with the old check name as label" unless step
  cmd = step["command"].to_s
  abort "step does not run :app:lintDebug via hosted-gradle.sh" unless cmd.include?("hosted-gradle.sh") && cmd.include?(":app:lintDebug")
  abort "step does not upload the lint report" unless (step["artifact_paths"] || []).any? { |a| a.include?("lint-results-debug.html") }
  puts "lint step: #{cmd}"
