# Controls for the RETRY behaviour fetch-play-apk.rb must exhibit on the
# runner's unstable link to androidpublisher.googleapis.com.
#
# The runner's direct path to Google hosts randomly resets TLS mid-call
# (seen on release build 141): Net::HTTP then sits in its read timeout until
# the job is killed, printing nothing. The fetcher must therefore (a) set
# bounded client timeouts, (b) retry the retryable failures with backoff and a
# progress line per attempt, (c) give up with a clear error after the last
# attempt, and (d) leave non-retryable failures alone.
#
# Unlike fetch-play-apk-api.test.rb, this file DELIBERATELY uses doubles:
# what is under test is the fetcher's own retry logic, not the gem's API
# surface (the API control certifies that separately against the real gem).
# The fetcher script is loaded (not executed) via its __FILE__ == $PROGRAM_NAME
# guard, and the flow methods are driven with a fake service.
require 'stringio'
require 'tmpdir'
require 'net/protocol' # Net::OpenTimeout/ReadTimeout
gem 'google-apis-androidpublisher_v3'
libs = Dir[File.expand_path("../../vendor/bundle/ruby/*/gems/*/lib", __dir__)]
$LOAD_PATH.unshift(*libs) unless libs.empty?
begin
  require 'google/apis/androidpublisher_v3'
rescue LoadError => e
  warn "FAIL: cannot load google-apis-androidpublisher_v3 (#{e.message})."
  warn "      Run `bundle install` first; this control needs the REAL gem (for the error classes)."
  exit 1
end
require 'open3'

SCRIPT = File.expand_path('fetch-play-apk.rb', __dir__)
load SCRIPT

PASS = [0]
FAIL = [0]
def check(name)
  ok = begin
    yield
  rescue StandardError => e
    puts "FAIL: #{name} (#{e.class}: #{e.message})"
    FAIL[0] += 1
    return
  end
  if ok
    PASS[0] += 1
    puts "ok: #{name}"
  else
    FAIL[0] += 1
    puts "FAIL: #{name}"
  end
end

def capture
  out, err = StringIO.new, StringIO.new
  o, e = $stdout, $stderr
  $stdout, $stderr = out, err
  result = yield
  [result, out.string, err.string]
ensure
  $stdout, $stderr = o, e
end

class FlakyListService
  attr_reader :list_calls

  def root_url
    'https://androidpublisher.googleapis.com/'
  end

  def initialize(failures)
    @failures = failures
    @list_calls = 0
  end

  def list_generatedapks(_package, _version_code)
    @list_calls += 1
    if @failures.positive?
      @failures -= 1
      raise Errno::ECONNRESET, 'Connection reset by peer'
    end
    Google::Apis::AndroidpublisherV3::GeneratedApksListResponse.new(
      generated_apks: [Google::Apis::AndroidpublisherV3::GeneratedApksPerSigningKey.new(
        certificate_sha256_hash: 'AB'
      )]
    )
  end
end

class AlwaysResetListService
  attr_reader :list_calls

  def root_url
    'https://androidpublisher.googleapis.com/'
  end

  def initialize
    @list_calls = 0
  end

  def list_generatedapks(_package, _version_code)
    @list_calls += 1
    raise Errno::ECONNRESET, 'Connection reset by peer'
  end
end

class NonRetryableListService
  attr_reader :list_calls

  def root_url
    'https://androidpublisher.googleapis.com/'
  end

  def initialize
    @list_calls = 0
  end

  def list_generatedapks(_package, _version_code)
    @list_calls += 1
    raise Google::Apis::ClientError, 'invalid credential (4xx is permanent)'
  end
end

class FlakyDownloadService
  attr_reader :download_calls

  def root_url
    'https://androidpublisher.googleapis.com/'
  end

  def initialize(failures)
    @failures = failures
    @download_calls = 0
  end

  def download_generatedapk(_package, _version_code, _download_id, download_dest:)
    @download_calls += 1
    if @failures.positive?
      @failures -= 1
      raise Net::ReadTimeout, 'Net::ReadTimeout'
    end
    download_dest.write('APKBYTES')
  end
end

# Two link drops, then a 0-byte "success" on the final attempt: exactly what a
# connection killed mid-response looks like at the HTTP layer.
class FailTwiceThenEmptyService
  attr_reader :download_calls

  def root_url
    'https://androidpublisher.googleapis.com/'
  end

  def initialize
    @download_calls = 0
  end

  def download_generatedapk(_package, _version_code, _download_id, download_dest:)
    @download_calls += 1
    if @download_calls <= 2
      raise Net::ReadTimeout, 'Net::ReadTimeout'
    end
    download_dest.write('')
  end
end

ZERO_BACKOFF = [0, 0].freeze

# All four proxy variables, so a test that fakes one can fully clear the
# environment regardless of what the host had set.
PROXY_KEYS = %w[https_proxy HTTPS_PROXY all_proxy ALL_PROXY].freeze

# One 0-byte "success", then real bytes: the empty body must RETRY (attempt 2),
# not abort.
class EmptyThenGoodService
  attr_reader :download_calls

  def root_url
    'https://androidpublisher.googleapis.com/'
  end

  def initialize
    @download_calls = 0
  end

  def download_generatedapk(_package, _version_code, _download_id, download_dest:)
    @download_calls += 1
    if @download_calls == 1
      download_dest.write('')
    else
      download_dest.write('APKBYTES')
    end
  end
end


check('script is loadable without executing main') do
  File.file?(SCRIPT) && File.read(SCRIPT).include?('$PROGRAM_NAME')
end

check('main logs the token stage before the list stage (three separable stages)') do
  body = File.read(SCRIPT)
  main_at = body.index('def main')
  tok = body.index('fetching token from oauth2.googleapis.com', main_at)
  list = body.index('fetch_generated_apks(service', main_at)
  !tok.nil? && !list.nil? && tok < list
end

check('configure_client logs the proxy the client will use') do
  body = File.read(SCRIPT)
  body.include?('Play API client proxy:')
end

check('configure_client sets proxy_url from the proxy env (explicit, not inherited)') do
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  old = ENV.to_h.slice(*PROXY_KEYS)
  begin
    ENV['https_proxy'] = 'http://127.0.0.1:7890'
    configure_client(svc)
    with_proxy = svc.client_options.proxy_url
    PROXY_KEYS.each { |k| ENV.delete(k) }
    configure_client(svc)
    no_proxy = svc.client_options.proxy_url
  ensure
    # Delete ALL four keys first (not just the ones the host had set): a key
    # that was unset before the test must not stay set to the fake value for
    # the rest of the file.
    PROXY_KEYS.each { |k| ENV.delete(k) }
    old.each { |k, v| ENV[k] = v }
  end
  with_proxy == 'http://127.0.0.1:7890' && no_proxy.nil?
end

check('the proxy log line never carries userinfo credentials') do
  # A proxy URL can embed credentials (http://user:pass@host:port); the log
  # must show only scheme://host:port -- never the userinfo.
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  old = ENV.to_h.slice(*PROXY_KEYS)
  out_text = nil
  begin
    ENV['https_proxy'] = 'http://secretuser:secretpass@proxy.internal:3128'
    _r, o, _e = capture { configure_client(svc) }
    out_text = o
  ensure
    # Delete ALL four keys first (not just the ones the host had set): a key
    # that was unset before the test must not stay set to the fake value for
    # the rest of the file.
    PROXY_KEYS.each { |k| ENV.delete(k) }
    old.each { |k, v| ENV[k] = v }
  end
  !out_text.nil? && out_text.include?('proxy.internal:3128') &&
    !out_text.include?('secretuser') && !out_text.include?('secretpass')
end

check('a scheme-less proxy URL is never logged raw, but the client still gets it') do
  # 'user:pass@host:port' parses as a URI with scheme="user" and no host; the
  # log must print (unparseable) rather than any form of the raw value.
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  old = ENV.to_h.slice(*PROXY_KEYS)
  out_text = nil
  raw = 'secretuser2:secretpass2@proxy.internal:3128'
  begin
    ENV['https_proxy'] = raw
    _r, o, _e = capture { configure_client(svc) }
    out_text = o
    applied = svc.client_options.proxy_url
  ensure
    # Delete ALL four keys first (not just the ones the host had set): a key
    # that was unset before the test must not stay set to the fake value for
    # the rest of the file.
    PROXY_KEYS.each { |k| ENV.delete(k) }
    old.each { |k, v| ENV[k] = v }
  end
  !out_text.nil? && !out_text.include?('secretuser2') && !out_text.include?('secretpass2') &&
    !out_text.include?(raw) && applied == raw
end

check('client timeouts are bounded (open 20s, read 60s: retries must fit the step)') do
  svc = configure_client(Google::Apis::AndroidpublisherV3::AndroidPublisherService.new)
  svc.client_options.open_timeout_sec == 20 && svc.client_options.read_timeout_sec == 60
end

check('a list call that resets twice succeeds on attempt 3 and reports each attempt with the host') do
  svc = FlakyListService.new(2)
  _r, out, err = capture { fetch_generated_apks(svc, 9616, attempts: 3, backoff: ZERO_BACKOFF) }
  svc.list_calls == 3 &&
    out.include?('attempt 3/3 ok') &&
    out.include?('androidpublisher.googleapis.com') &&
    err.include?('attempt 1/3') && err.include?('attempt 2/3') &&
    err.include?('Connection reset by peer') && err.include?('retrying')
end

check('persistent resets exhaust the attempts and raise instead of hanging') do
  svc = AlwaysResetListService.new
  raised = false
  _r, _o, err = capture do
    begin
      fetch_generated_apks(svc, 9616, attempts: 3, backoff: ZERO_BACKOFF)
    rescue Errno::ECONNRESET
      raised = true
    end
  end
  raised && svc.list_calls == 3 && err.include?('giving up')
end

check('a non-retryable 4xx raises immediately without a second attempt') do
  svc = NonRetryableListService.new
  raised = false
  _r, _o, _e = capture do
    begin
      fetch_generated_apks(svc, 9616, attempts: 3, backoff: ZERO_BACKOFF)
    rescue Google::Apis::ClientError
      raised = true
    end
  end
  raised && svc.list_calls == 1
end

dir = File.join(Dir.mktmpdir, 'apk')
Dir.mkdir(dir)

check('a download that times out once succeeds on retry and renames the file') do
  svc = FlakyDownloadService.new(1)
  out_path = File.join(dir, 'a.apk')
  _r, out, _e = capture { download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 3, backoff: ZERO_BACKOFF) }
  svc.download_calls == 2 && File.size(out_path) == 8 && !File.exist?("#{out_path}.part") &&
    out.include?('download universal APK') &&
    # The log must say WHERE and HOW MUCH: two hangs on a "clean" path looked
    # deterministic, so each attempt names the host and a finished attempt
    # reports the byte count it moved.
    out.include?('androidpublisher.googleapis.com') && out.include?('8 bytes')
end

check('an empty download is treated as retryable, then fatal with the .part removed') do
  svc = FailTwiceThenEmptyService.new
  out_path = File.join(dir, 'b.apk')
  raised_message = nil
  _r, _o, err = capture do
    begin
      download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 3, backoff: ZERO_BACKOFF)
    rescue EmptyDownloadError => e
      raised_message = e.message
    end
  end
  !raised_message.nil? && raised_message.include?('closed the connection') && svc.download_calls == 3 &&
    !File.exist?("#{out_path}.part") && !File.exist?(out_path)
end

check('an empty FIRST attempt is retried and a later attempt succeeds') do
  # The empty body must RETRY, not abort: a connection that dies before the
  # first byte is the same dropped link as a reset.
  svc = EmptyThenGoodService.new
  out_path = File.join(dir, 'c.apk')
  _r, out, err = capture { download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 3, backoff: ZERO_BACKOFF) }
  svc.download_calls == 2 && File.size(out_path) == 8 && !File.exist?("#{out_path}.part") &&
    err.include?('attempt 1/3') && out.include?('attempt 2/3 ok')
end

puts "#{PASS[0]} passed, #{FAIL[0]} failed"
exit(FAIL[0].zero? ? 0 : 1)
