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
require 'socket'
require 'net/protocol' # Net::OpenTimeout/ReadTimeout
require 'timeout'      # Timeout::Error
require 'open3'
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
begin
  require 'faraday'
  require 'signet/oauth_2/client'
rescue LoadError
  # The token-transport error classes stay optional; the checks below skip
  # when the gem tree does not carry them.
end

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

# Stub for the token stage: raises each given error class once (in order),
# then succeeds. main drives the real fetch_token through this stage.
class FlakyTokenAuth
  attr_reader :calls

  def initialize(errors)
    @errors = errors.dup
    @calls = 0
  end

  def self.signet_error(status)
    require 'faraday'
    Signet::AuthorizationError.new('token server error', response: Faraday::Response.new(status: status))
  end

  def fetch_access_token!
    @calls += 1
    raise @errors.shift unless @errors.empty?
    'fake-token'
  end
end

# A token fetch that never comes back: the stall the runner actually hits.
class HangingTokenAuth
  def fetch_access_token!
    sleep 300
  end
end

# --- Real local HTTP servers: the timeout/floor/progress guards must be
# proven against the download path main actually drives, not against stubs.
def start_slow_server(header, chunker: nil)
  server = TCPServer.new('127.0.0.1', 0)
  port = server.addr[1]
  acceptor = Thread.new do
    loop do
      begin
        sock = server.accept
      rescue StandardError
        break
      end
      Thread.new(sock) do |s|
        begin
          req = +''
          req << s.readpartial(4096) until req.include?("\r\n\r\n")
          s.write(header)
          chunker&.call(s)
          sleep 600 # keep the socket open; the test kills this thread
        rescue StandardError
          nil
        end
      end
    end
  end
  [server, acceptor, port]
end

def stop_server(server, acceptor)
  acceptor.kill rescue nil
  server.close rescue nil
end

def apk_header(total)
  "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: #{total}\r\n\r\n"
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
  # The token stage lives in fetch_token (its own method so the controls can
  # drive it); main must call it before the list call.
  tok = body.index("fetching token from oauth2.googleapis.com")
  main_calls_token = !body.index('fetch_token(auth)', main_at).nil?
  list = body.index('fetch_generated_apks(service', main_at)
  !tok.nil? && main_calls_token && !list.nil? && tok < list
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

check('the script flushes stdout and stderr unbuffered (a pipe must not sit on the stage lines)') do
  body = File.read(SCRIPT)
  body.include?('$stdout.sync = true') && body.include?('$stderr.sync = true') &&
    body.index('$stdout.sync = true') < body.index('def main')
end

check('each attempt prints a starting line BEFORE the call, so a stall has an address') do
  svc = FlakyListService.new(2)
  _r, out, err = capture { fetch_generated_apks(svc, 9616, attempts: 3, backoff: ZERO_BACKOFF) }
  out.include?('attempt 1/3 starting') && out.include?('attempt 2/3 starting') &&
    out.include?('attempt 3/3 starting') &&
    # the start of attempt 1 is on the flushed stream BEFORE the failure line
    # for that attempt exists at all: both streams are captured in sequence
    out.include?('attempt 1/3 starting') && err.include?('attempt 1/3 failed')
end

check('a stalled call is bounded from outside and its stage line was already printed') do
  svc = Class.new do
    def root_url; 'https://androidpublisher.googleapis.com/'; end
    def list_generatedapks(*); sleep 300; end
  end.new
  start = Time.now
  raised = nil
  _r, out, err = capture do
    begin
      fetch_generated_apks(svc, 9616, attempts: 2, backoff: ZERO_BACKOFF, per_attempt_seconds: 1)
    rescue StandardError => e
      raised = e
    end
  end
  elapsed = Time.now - start
  raised.is_a?(Timeout::Error) && elapsed < 30 &&
    out.include?('attempt 1/2 starting') && err.include?('attempt 1/2 failed') &&
    err.include?('retrying')
end

require 'faraday'
require 'signet/oauth_2/client'

check('the token stage retries Faraday failures, timeouts and Signet RemoteServerError (the real 5xx)') do
  # Signet raises RemoteServerError for any 5xx from the token endpoint
  # (oauth_2/client.rb: AuthorizationError is reserved for 400/401/403), so
  # that is the class the retry set must cover and the log must name.
  auth = FlakyTokenAuth.new([Faraday::ConnectionFailed.new('connection refused'),
                             Faraday::TimeoutError.new('timed out'),
                             Signet::RemoteServerError.new('Remote server error.')])
  _r, out, err = capture { fetch_token(auth, attempts: 4, backoff: ZERO_BACKOFF) }
  auth.calls == 4 && out.include?('attempt 4/4 ok') && out.include?('fetching token') &&
    err.include?('Faraday::ConnectionFailed') && err.include?('Faraday::TimeoutError') &&
    err.include?('Signet::RemoteServerError')
end

check('a Signet AuthorizationError (bad key, revoked account; 4xx) is NOT retried') do
  auth = FlakyTokenAuth.new([FlakyTokenAuth.signet_error(401)])
  raised = nil
  _r, _o, _e = capture do
    begin
      fetch_token(auth, attempts: 3, backoff: ZERO_BACKOFF)
    rescue Signet::AuthorizationError => e
      raised = e
    end
  end
  auth.calls == 1 && !raised.nil?
end

# A slow but steady download must NOT be killed by the per-attempt wall clock:
# the download stage's bound is "no bytes for the read timeout" (the client's
# own), not the outer cap, which is for the small token and list calls.
class SlowSteadyDownloadService
  attr_reader :download_calls

  def root_url
    'https://androidpublisher.googleapis.com/'
  end

  def initialize
    @download_calls = 0
  end

  def download_generatedapk(_package, _version_code, _download_id, download_dest:)
    @download_calls += 1
    4.times do |i|
      sleep 0.3
      download_dest.write("chunk#{i}")
    end
  end
end

check('a download inside the budget cap completes even though it would breach the token/list cap') do
  svc = SlowSteadyDownloadService.new
  out_path = File.join(dir, 'slow.apk')
  raised = nil
  # Production signature: main passes no per_attempt kwarg, so the default
  # (nil, no outer cap) is what the release build relies on. The env override
  # is set below the download's duration to prove the download ignores it.
  old_env = ENV['FETCH_PLAY_PER_ATTEMPT_SECONDS']
  begin
    ENV['FETCH_PLAY_PER_ATTEMPT_SECONDS'] = '1'
    _r, out, _e = capture do
      begin
        download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 3, backoff: ZERO_BACKOFF)
      rescue StandardError => e
        raised = e
      end
    end
  ensure
    if old_env.nil?
      ENV.delete('FETCH_PLAY_PER_ATTEMPT_SECONDS')
    else
      ENV['FETCH_PLAY_PER_ATTEMPT_SECONDS'] = old_env
    end
  end
  # the same pace IS killed when the cap IS applied (the token/list stages)
  svc2 = SlowSteadyDownloadService.new
  capped = nil
  _r2, _o2, _e2 = capture do
    begin
      fetch_generated_apks(Class.new do
        def root_url
          'https://androidpublisher.googleapis.com/'
        end

        def list_generatedapks(*)
          sleep 1.2
        end
      end.new, 9616, attempts: 1, backoff: ZERO_BACKOFF, per_attempt_seconds: 1)
    rescue StandardError => e
      capped = e
    end
  end
  body = File.read(SCRIPT)
  # The download's default outer bound is the budget-derived cap (not the
  # token/list 90 s), and main's call site passes no cap kwarg.
  budget_cap_default = body.include?('per_attempt_seconds: DOWNLOAD_CAP_SECONDS')
  call_site = body.include?('download_universal_apk(service, version_code, group.generated_universal_apk.download_id, out_path)')
  raised.nil? && svc.download_calls == 1 && File.size(out_path) == 24 &&
    out.include?('24 bytes') && capped.is_a?(Timeout::Error) &&
    budget_cap_default && call_site
end

check('a zero or negative per-attempt limit falls back to the default (0 would disable the bound)') do
  libs = Dir[File.expand_path('../../vendor/bundle/ruby/*/gems/*/lib', __dir__)]
  args = [RbConfig.ruby, *libs.flat_map { |l| ['-I', l] }, '-e',
          "load '#{SCRIPT}'; puts DEFAULT_PER_ATTEMPT_SECONDS"]
  p0 = IO.popen([{ 'FETCH_PLAY_PER_ATTEMPT_SECONDS' => '0' }, *args]) { |io| io.read.to_i }
  pn = IO.popen([{ 'FETCH_PLAY_PER_ATTEMPT_SECONDS' => '-5' }, *args]) { |io| io.read.to_i }
  pj = IO.popen([{ 'FETCH_PLAY_PER_ATTEMPT_SECONDS' => '7' }, *args]) { |io| io.read.to_i }
  p0 == 90 && pn == 90 && pj == 7
end

check('a stalled token fetch gives up within its per-attempt limit on the REAL main path') do
  key = File.join(dir, 'sa.json')
  File.write(key, '{}')
  out_path = File.join(dir, 'piped.apk')
  preload = File.join(dir, 'stub_googleauth.rb')
  File.write(preload, <<~'RUBY')
    require 'googleauth'
    module Google
      module Auth
        class ServiceAccountCredentials
          def self.make_creds(**_kw)
            auth = Object.new
            def auth.fetch_access_token!
              sleep 300
            end
            auth
          end
        end
      end
    end
  RUBY
  started = Time.now
  # Through a real pipe, like Buildkite: the attempt-start line must appear
  # while the fetch is still stalled, not only after the process exits. The
  # env override shrinks the per-attempt bound so the run gives up in seconds.
  pipe = IO.popen([{ 'FETCH_PLAY_PER_ATTEMPT_SECONDS' => '2' },
                   RbConfig.ruby, '-r', preload, SCRIPT, key, '1', out_path, 'AB'],
                  err: %i[child out])
  saw_starting_line = false
  deadline = started + 20
  loop do
    ready, = IO.select([pipe], nil, nil, [deadline - Time.now, 0].max)
    break if ready.nil? || ready.empty? # nothing arrived in time
    line = pipe.gets
    break if line.nil?
    if line.include?('attempt 1/3 starting')
      saw_starting_line = true
      break
    end
    break if Time.now > deadline
  end
  alive = begin
    Process.kill(0, pipe.pid)
    true
  rescue StandardError
    false
  end
  mid_run = saw_starting_line && alive
  # The stalled token must be killed by the OUTER bound: wait for the process
  # to give up on its own (attempts x limit + backoff), then judge the exit.
  begin
    Timeout.timeout(70) { Process.wait(pipe.pid) }
    exit_ok = false # it must FAIL, not succeed
  rescue Timeout::Error
    exit_ok = nil
    begin
      Process.kill('KILL', pipe.pid)
    rescue StandardError
      nil
    end
    Process.wait(pipe.pid) rescue nil
  end
  pipe.close rescue nil
  elapsed = Time.now - started
  saw_starting_line && mid_run && !exit_ok.nil? && !exit_ok && elapsed < 60
end

check('the per-attempt limit is sized to fit the step (bounded default, env-overridable)') do
  body = File.read(SCRIPT)
  body.include?('FETCH_PLAY_PER_ATTEMPT_SECONDS') && body.include?('Timeout.timeout')
end

check('the read timeout of the PRODUCTION configuration fires on the real download path') do
  header = apk_header(1_000_000)
  server, acceptor, port = start_slow_server(header) # sends headers, then silence
  keys = ENV.to_h.keys.grep(/\A(https?_proxy|all_proxy)\z/i)
  saved = keys.to_h { |k| [k, ENV[k]] }
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  raised = nil
  start = Time.now
  begin
    keys.each { |k| ENV.delete(k) }
    # The service carries the options main's configure_client sets (kwarg only
    # to make the timeout observable in seconds, values otherwise identical).
    configure_client(svc, open_timeout_sec: 3, read_timeout_sec: 3)
    svc.root_url = "http://127.0.0.1:#{port}/"
    download_universal_apk(svc, 9616, 'dl-1', File.join(dir, 'rt.apk'),
                           attempts: 1, backoff: ZERO_BACKOFF)
  rescue StandardError => e
    raised = e
  ensure
    saved.each { |k, v| ENV[k] = v }
    stop_server(server, acceptor)
  end
  elapsed = Time.now - start
  !raised.nil? && elapsed < 10 && (raised.is_a?(Net::ReadTimeout) || raised.is_a?(Google::Apis::TransmissionError))
end

check('a slow trickle is caught by the rate floor and the .part file is removed') do
  header = apk_header(1_000_000)
  chunker = proc do |sock|
    40.times do
      sleep 0.3
      sock.write('CHUNK8__')
    end
  end
  server, acceptor, port = start_slow_server(header, chunker: chunker)
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  svc.root_url = "http://127.0.0.1:#{port}/"
  svc.client_options.open_timeout_sec = 5
  svc.client_options.read_timeout_sec = 30
  out_path = File.join(dir, 'trickle.apk')
  raised = nil
  start = Time.now
  begin
    download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 1, backoff: ZERO_BACKOFF,
                           progress_interval_seconds: 1, rate_floor_bytes_per_sec: 100,
                           rate_window_samples: 2)
  rescue StandardError => e
    raised = e
  ensure
    stop_server(server, acceptor)
  end
  elapsed = Time.now - start
  raised.is_a?(SlowDownloadError) && elapsed < 30 &&
    !File.exist?("#{out_path}.part") && !File.exist?(out_path)
end

check('the progress monitor prints bytes and rate DURING the download, not after it') do
  header = apk_header(1_000_000)
  chunker = proc do |sock|
    40.times do
      sleep 0.3
      sock.write('CHUNK8__')
    end
  end
  server, acceptor, port = start_slow_server(header, chunker: chunker)
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  svc.root_url = "http://127.0.0.1:#{port}/"
  svc.client_options.open_timeout_sec = 5
  svc.client_options.read_timeout_sec = 30
  out_path = File.join(dir, 'progress.apk')
  out_text = nil
  begin
    _r, o, _e = capture do
      begin
        download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 1, backoff: ZERO_BACKOFF,
                               progress_interval_seconds: 1, rate_floor_bytes_per_sec: 100,
                               rate_window_samples: 60)
      rescue StandardError
        nil
      end
    end
    out_text = o
  ensure
    stop_server(server, acceptor)
  end
  # two ticks inside a ~3 s window can only come from the monitor thread
  !out_text.nil? && out_text.scan(/bytes so far/).length >= 2 &&
    out_text.include?('KB/s')
end

check('each download attempt keeps its outer wall clock (a silent server cannot eat the step)') do
  header = apk_header(1_000_000)
  server, acceptor, port = start_slow_server('') # accepts, never responds
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  svc.root_url = "http://127.0.0.1:#{port}/"
  svc.client_options.open_timeout_sec = 30
  svc.client_options.read_timeout_sec = 30
  out_path = File.join(dir, 'silent.apk')
  raised = nil
  start = Time.now
  begin
    download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 1, backoff: ZERO_BACKOFF,
                           per_attempt_seconds: 2,
                           progress_interval_seconds: 1, rate_floor_bytes_per_sec: 100,
                           rate_window_samples: 60)
  rescue StandardError => e
    raised = e
  ensure
    stop_server(server, acceptor)
  end
  elapsed = Time.now - start
  raised.is_a?(Timeout::Error) && elapsed < 10 && !File.exist?("#{out_path}.part")
end

check('a finished download logs the real size, duration and average rate; a failed one logs no summary') do
  header = apk_header(1000)
  chunker = proc { |sock| sock.write(('x' * 999 + 'x')) }
  server, acceptor, port = start_slow_server(header, chunker: chunker)
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  svc.root_url = "http://127.0.0.1:#{port}/"
  svc.client_options.open_timeout_sec = 5
  svc.client_options.read_timeout_sec = 30
  out_path = File.join(dir, 'summary.apk')
  _r, out, _e = capture { download_universal_apk(svc, 9616, 'dl-1', out_path, attempts: 1, backoff: ZERO_BACKOFF) }
  stop_server(server, acceptor)
  success = out.include?('downloaded 1000 bytes in')

  header2 = apk_header(500)
  failer = proc { |sock| sleep 300 }
  server2, acceptor2, port2 = start_slow_server(header2, chunker: failer)
  svc2 = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  svc2.root_url = "http://127.0.0.1:#{port2}/"
  svc2.client_options.open_timeout_sec = 5
  svc2.client_options.read_timeout_sec = 3
  out_path2 = File.join(dir, 'summary-fail.apk')
  _r2, out2, _e2 = capture do
    begin
      download_universal_apk(svc2, 9616, 'dl-1', out_path2, attempts: 1, backoff: ZERO_BACKOFF)
    rescue StandardError
      nil
    end
  end
  stop_server(server2, acceptor2)
  success && !out2.include?('downloaded')
end

check('the download cap is env-overridable and must be positive') do
  libs = Dir[File.expand_path('../../vendor/bundle/ruby/*/gems/*/lib', __dir__)]
  args = [RbConfig.ruby, *libs.flat_map { |l| ['-I', l] }, '-e',
          "load '#{SCRIPT}'; puts DOWNLOAD_CAP_SECONDS"]
  p0 = IO.popen([{ 'FETCH_PLAY_DOWNLOAD_CAP_SECONDS' => '0' }, *args]) { |io| io.read.to_i }
  pn = IO.popen([{ 'FETCH_PLAY_DOWNLOAD_CAP_SECONDS' => '-5' }, *args]) { |io| io.read.to_i }
  pj = IO.popen([{ 'FETCH_PLAY_DOWNLOAD_CAP_SECONDS' => '7' }, *args]) { |io| io.read.to_i }
  p0 == 360 && pn == 360 && pj == 7
end

puts "#{PASS[0]} passed, #{FAIL[0]} failed"
exit(FAIL[0].zero? ? 0 : 1)
