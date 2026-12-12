#!/usr/bin/env ruby
# Fetch Play's signed universal APK for a version code via the Play Developer
# API (generatedapks). Uses the same service account as the upload.
# Usage: fetch-play-apk.rb <service-account.json> <versionCode> <out.apk> <play-sha256-pin>
# Prints the signing-key certificate SHA-256 Play reports, for the caller's
# pin check. Exits non-zero on any failure; never leaves a partial output
# (downloads to <out>.part, renames on success).
#
# The runner's direct link to Google hosts randomly resets TLS mid-call
# (seen on release build 141): the API client then either raises a connection
# error or sits in its read timeout until the job is killed, printing nothing.
# Every API call therefore runs with bounded client timeouts, inside a retry
# loop with a progress line per attempt and backoff between attempts, and a
# clear give-up error after the last attempt. Non-retryable (permanent) errors
# propagate on the first occurrence.
require 'google/apis/androidpublisher_v3'
require 'googleauth'
require 'uri'
require 'timeout'

# Stage lines must reach the job log while the fetch is still running: under
# Buildkite stdout is a pipe, and Ruby block-buffers it, so unflushed progress
# would sit in the buffer until exit -- which is exactly when you no longer
# need it. (Build 142: twelve silent minutes inside the fetch step.)
$stdout.sync = true
$stderr.sync = true

PACKAGE = 'fm.auris'.freeze

# Errors that mean "the link dropped mid-call" -- retry these. Permanent
# protocol failures that the Google API CLIENT itself surfaces as ClientError /
# ServerError-like are NOT retried here (the client's own retry handles
# transient HTTP statuses there, and a 4xx will never succeed on a retry);
# note this does not cover the TOKEN transport: Signet's RemoteServerError
# (a 5xx from the token endpoint) IS retried below.
# A connection that dies before the first byte still "succeeds" at the HTTP
# layer with a zero-byte file; that is the same dropped link and must retry
# A 0-byte body MUST be in the retried set: aborting on attempt 1 would make
# one unlucky connection fatal.
class EmptyDownloadError < StandardError; end

# Raised when the download's averaged rate falls below the floor: a link that
# trickles would otherwise hold the step open for its whole time limit.
class SlowDownloadError < StandardError; end

# The token does NOT go through the API client's bounded options: googleauth
# fetches it via Signet/Faraday with its own client, so a reset or hang there
# surfaces as Faraday or Signet errors. Both are locked dependencies of
# googleauth, so they are required plainly -- a missing gem must fail the
# load, not silently strip the token stage of its retries.
require 'faraday'
require 'signet/oauth_2/client'

RETRYABLE_ERRORS = [
  Errno::ECONNRESET,
  Errno::ECONNREFUSED,
  Errno::ETIMEDOUT,
  Errno::EPIPE,
  OpenSSL::SSL::SSLError,
  Net::OpenTimeout,
  Net::ReadTimeout,
  Google::Apis::TransmissionError,
  EmptyDownloadError,
  SlowDownloadError,
  Timeout::Error,
  # RemoteServerError is Signet's 5xx class from the token endpoint.
  # AuthorizationError (Signet's 400/401/403 class) stays out: a bad key or
  # revoked account is permanent and must fail on attempt 1, never retry.
  # A non-2xx like 429 arrives as UnexpectedStatusError and is not retried.
  Faraday::ConnectionFailed,
  Faraday::TimeoutError,
  Signet::RemoteServerError,
].freeze

DEFAULT_ATTEMPTS = 3
DEFAULT_BACKOFF_SECONDS = [2, 8].freeze
# Each attempt is bounded from OUTSIDE by a wall-clock timeout, because some
# transports ignore the client's open/read timeouts (the token fetch does).
# Worst case is attempts x (limit + backoff); 90 s keeps three attempts well
# inside the release step's time budget. Env-overridable so controls can run
# it in seconds instead of minutes.
DEFAULT_PER_ATTEMPT_SECONDS = begin
  parsed = Integer(ENV['FETCH_PLAY_PER_ATTEMPT_SECONDS'] || 90)
  # Timeout.timeout(0) means NO timeout, so a 0 or negative value would
  # silently reinstate the unlimited hang this bound exists to prevent.
  if parsed.positive?
    parsed
  else
    warn "FETCH_PLAY_PER_ATTEMPT_SECONDS=#{parsed} is not a positive number of seconds; using 90"
    90
  end
rescue ArgumentError
  warn "FETCH_PLAY_PER_ATTEMPT_SECONDS is not an integer; using 90"
  90
end.freeze

# Outer wall clock for each DOWNLOAD attempt. Play's API exposes no size
# field for the universal APK, so this is budget-derived, not size-derived:
# three attempts with backoff must fit the release step's 20-minute limit,
# which puts a single attempt at ~6 minutes. Any download that cannot finish
# inside one attempt would blow the step inside three anyway.
DOWNLOAD_CAP_SECONDS = begin
  parsed = Integer(ENV['FETCH_PLAY_DOWNLOAD_CAP_SECONDS'] || 360)
  if parsed.positive?
    parsed
  else
    warn "FETCH_PLAY_DOWNLOAD_CAP_SECONDS=#{parsed} is not a positive number of seconds; using 360"
    360
  end
rescue ArgumentError
  warn "FETCH_PLAY_DOWNLOAD_CAP_SECONDS is not an integer; using 360"
  360
end.freeze

# The rate floor pairs with the cap: floor x cap must exceed the APK size
# with margin, so a link AT the floor can still finish inside one attempt.
# Measured size: the universal APK for the 9616 AAB is 285,756,591 bytes
# (built with bundletool --mode=universal; debug-signed, size reference
# only). Arithmetic: 285,756,591 x 1.2 = ~342.9 MB; / 360 s
# = ~952 KB/s, rounded up to 1 MB/s. On hosted machines that is
# comfortable; on a slow link the step now fails fast by design. The
# Content-Length log at download start cross-checks the size every run.
MIN_RATE_BYTES_PER_SEC = begin
  parsed = Integer(ENV['FETCH_PLAY_MIN_RATE_BYTES_PER_SEC'] || 1_000_000)
  if parsed.positive?
    parsed
  else
    warn "FETCH_PLAY_MIN_RATE_BYTES_PER_SEC=#{parsed} is not a positive rate; using 1000000"
    1_000_000
  end
rescue ArgumentError
  warn "FETCH_PLAY_MIN_RATE_BYTES_PER_SEC is not an integer; using 1000000"
  1_000_000
end.freeze

PROGRESS_INTERVAL_SECONDS = 15
RATE_WINDOW_SAMPLES = 4 # 4 x 15 s = the 60 s averaging window

def die(msg)
  warn "FAIL: #{msg}"
  exit 1
end

def first_line(error)
  error.message.to_s.lines.first.to_s.strip
end

# Bounded timeouts so a stalled link fails inside the attempt instead of
# sitting until the job's own kill signal. The read timeout is ~a minute
# without progress so several retries fit the release step's time limit.
def configure_client(service, open_timeout_sec: 20, read_timeout_sec: 60)
  service.client_options.open_timeout_sec = open_timeout_sec
  service.client_options.read_timeout_sec = read_timeout_sec
  # The same call succeeds from a shell WITH proxy env set while the job hangs,
  # so don't let the client inherit an ambiguous proxy
  # context: read the proxy explicitly, log what the client will use, and let
  # the instrumented build show whether the proxy path is where it sat.
  proxy = [ENV['https_proxy'], ENV['HTTPS_PROXY'], ENV['all_proxy'], ENV['ALL_PROXY']].compact.first
  service.client_options.proxy_url = proxy
  # A proxy URL may embed credentials (user:pass@host); the log shows only
  # scheme://host:port -- never the userinfo -- and a value that does not
  # parse as scheme://host:port is never logged raw at all. The client still
  # gets the raw URL either way.
  parsed = begin
    URI.parse(proxy.to_s)
  rescue StandardError
    nil
  end
  proxy_label = if parsed && parsed.host && parsed.scheme
                  "#{parsed.scheme}://#{parsed.host}:#{parsed.port}"
                else
                  '(unparseable proxy URL)'
                end
  puts "Play API client proxy: #{proxy ? proxy_label : 'none (direct)'}"
  service
end

# One progress line per attempt, backoff between attempts, and a raise (not a
# hang) once the attempts are exhausted. `backoff` is seconds between attempts.
# Shared tail for a failed attempt: give up on the last attempt, otherwise
# warn and back off before the next one.
def retry_or_raise(label, error, attempt, attempts, backoff)
  if attempt == attempts
    warn "#{label}: attempt #{attempt}/#{attempts} failed (#{error.class}: #{first_line(error)}) -- giving up"
    raise error
  end
  wait_seconds = backoff[attempt - 1] || backoff.last || 0
  warn "#{label}: attempt #{attempt}/#{attempts} failed (#{error.class}: #{first_line(error)}); retrying in #{wait_seconds}s"
  sleep(wait_seconds)
end

def with_retry(label, attempts: DEFAULT_ATTEMPTS, backoff: DEFAULT_BACKOFF_SECONDS,
               per_attempt_seconds: DEFAULT_PER_ATTEMPT_SECONDS)
  (1..attempts).each do |attempt|
    # The starting line goes out BEFORE the call, flushed: a stall then has an
    # address in the log (which stage, which attempt) instead of silence.
    puts "#{label}: attempt #{attempt}/#{attempts} starting"
    begin
      # per_attempt_seconds: nil disables the outer wall clock -- for the
      # download stage, whose real bound is the client read timeout (no bytes
      # for 60 s kills the attempt), because a slow but steady download of a
      # large APK can legitimately outlast any fixed cap.
      result = if per_attempt_seconds
                 Timeout.timeout(per_attempt_seconds) { yield(attempt) }
               else
                 yield(attempt)
               end
    rescue *RETRYABLE_ERRORS => e
      retry_or_raise(label, e, attempt, attempts, backoff)
    else
      puts "#{label}: attempt #{attempt}/#{attempts} ok"
      return result
    end
  end
end

def api_host(service)
  URI(service.root_url.to_s).host rescue nil
end

# Stage 1 of 3: token. The token transport (Signet/Faraday) ignores the API
# client's timeout options, so this stage relies on with_retry's outer
# Timeout for its bound and on RETRYABLE_ERRORS for its retry set.
def fetch_token(auth, attempts: DEFAULT_ATTEMPTS, backoff: DEFAULT_BACKOFF_SECONDS,
                per_attempt_seconds: DEFAULT_PER_ATTEMPT_SECONDS)
  with_retry('fetching token from oauth2.googleapis.com', attempts: attempts,
             backoff: backoff, per_attempt_seconds: per_attempt_seconds) do
    auth.fetch_access_token!
  end
end

def fetch_generated_apks(service, version_code, attempts: DEFAULT_ATTEMPTS, backoff: DEFAULT_BACKOFF_SECONDS,
                         per_attempt_seconds: DEFAULT_PER_ATTEMPT_SECONDS)
  host = api_host(service)
  with_retry("listing generated APKs from #{host}", attempts: attempts, backoff: backoff,
             per_attempt_seconds: per_attempt_seconds) do
    resp = service.list_generatedapks(PACKAGE, version_code)
    resp.generated_apks || []
  end
end

# Wraps the download file to count bytes as they land, so the log shows how
# far a download got before a link drop or timeout: a deterministic stall
# must be locatable, not guessable.
class ByteCountingDest
  attr_reader :bytes
  attr_reader :io

  def initialize(io, label, report_every: 64 * 1024 * 1024)
    @io = io
    @label = label
    @bytes = 0
    @next_report = report_every
    @slow = false
  end

  # Set by the rate monitor when the averaged rate drops below the floor; the
  # NEXT write raises, so a trickle fails inside the running attempt instead
  # of at some later checkpoint.
  def slow!
    @slow = true
  end

  def write(*args)
    raise SlowDownloadError, 'download rate fell below the minimum floor' if @slow
    n = @io.write(*args)
    @bytes += n
    if @bytes >= @next_report
      puts "#{@label}: downloaded #{@bytes} bytes so far"
      @next_report += 64 * 1024 * 1024
    end
    n
  end

  # The API client's media download streams with both write and <<; count them
  # the same way.
  def <<(chunk)
    write(chunk)
    self
  end
end

# A background thread that (a) prints bytes-so-far and rate every interval,
# so a stall or trickle is visible in the log WHILE it happens, and (b) flags
# the destination when the averaged rate drops below the floor. A thread, not
# return-time logging: a silent download prints nothing from the writer side,
# because nothing arrives to write.
class DownloadWatchdog
  def initialize(dest, label, interval: PROGRESS_INTERVAL_SECONDS,
                 floor: MIN_RATE_BYTES_PER_SEC, window: RATE_WINDOW_SAMPLES,
                 clock: -> { Process.clock_gettime(Process::CLOCK_MONOTONIC) })
    @dest = dest
    @label = label
    @interval = interval
    @floor = floor
    @window = window
    @clock = clock
    @samples = []
    @mutex = Mutex.new
    @thread = nil
    # The window starts with a sample at bytes 0, so the first full window
    # really covers interval x window seconds of the attempt.
    @samples = [[0, @clock.call]]
  end

  def start
    @thread = Thread.new do
      last_bytes = @dest.bytes
      last_time = @clock.call
      loop do
        sleep @interval
        now = @clock.call
        bytes = @dest.bytes
        rate = (bytes - last_bytes).to_f / (now - last_time)
        @mutex.synchronize do
          @samples << [bytes, now]
          @samples.shift while @samples.length > @window + 1
          first_bytes, first_time = @samples.first
          avg = (bytes - first_bytes).to_f / (now - first_time)
          if @samples.length >= @window + 1 && avg < @floor
            warn "#{@label}: rate #{(avg / 1024).round(1)} KB/s over the last #{@interval * (@samples.length - 1)}s is below the #{(@floor / 1024).round(1)} KB/s floor -- failing this attempt"
            @dest.slow!
          end
        end
        puts "#{@label}: downloaded #{bytes} bytes so far (#{(rate / 1024).round(1)} KB/s)"
        last_bytes = bytes
        last_time = now
      end
    end
  end

  def stop
    @thread&.kill
    @thread&.join
  end
end

# Best-effort: ask the download endpoint for its size before the real
# download, so the log shows the expected total (a stall can then be judged
# against it). Uses Range so a conforming server answers 206 + Content-Range
# with almost no transfer; a plain Content-Length works too. NEVER fatal:
# a probe failure only means the size stays unknown.
def expected_apk_bytes(service, version_code, download_id)
  uri = URI.join(service.root_url,
                 "androidpublisher/v3/applications/#{PACKAGE}/generatedApks/#{version_code}/downloads/#{download_id}:download")
  token = service.authorization.respond_to?(:access_token) ? service.authorization.access_token : nil
  proxy = service.client_options.proxy_url ? URI.parse(service.client_options.proxy_url) : nil
  http = if proxy&.host
           user = proxy.userinfo ? proxy.userinfo.split(':', 2)[0] : nil
           pass = proxy.userinfo ? proxy.userinfo.split(':', 2)[1] : nil
           Net::HTTP.new(uri.host, uri.port, proxy.host, proxy.port, user, pass)
         else
           Net::HTTP.new(uri.host, uri.port)
         end
  http.use_ssl = uri.scheme == 'https'
  http.open_timeout = 3
  http.read_timeout = 3
  get = Net::HTTP::Get.new(uri.request_uri, 'Range' => 'bytes=0-0')
  get['Authorization'] = "Bearer #{token}" if token
  res = http.start { |h| h.request(get) }
  if (cr = res['content-range'])
    total = cr.split('/').last
    return Integer(total) if total =~ /^\d+$/
  end
  Integer(res['content-length']) if res['content-length'] && res['content-length'].to_i > 1
rescue StandardError => e
  warn "expected size probe failed: #{e.class}"
  nil
end

# Downloads to <out_path>.part and renames on success, so a killed or failed
# attempt never leaves a partial file at the real path. An empty body is the
# dropped-connection signature and retries like any other reset.
def download_universal_apk(service, version_code, download_id, out_path, attempts: DEFAULT_ATTEMPTS,
                           backoff: DEFAULT_BACKOFF_SECONDS, per_attempt_seconds: DOWNLOAD_CAP_SECONDS,
                           progress_interval_seconds: PROGRESS_INTERVAL_SECONDS,
                           rate_floor_bytes_per_sec: MIN_RATE_BYTES_PER_SEC,
                           rate_window_samples: RATE_WINDOW_SAMPLES)
  tmp = "#{out_path}.part"
  host = api_host(service)
  expected = expected_apk_bytes(service, version_code, download_id)
  puts "downloading universal APK from #{host}: expected #{expected ? "#{expected} bytes (Content-Length)" : 'size unknown (no Content-Length)'}"
  begin
    with_retry("downloading universal APK from #{host}", attempts: attempts, backoff: backoff,
               per_attempt_seconds: per_attempt_seconds) do
      dest = ByteCountingDest.new(File.open(tmp, 'wb'), 'download universal APK')
      watchdog = DownloadWatchdog.new(dest, 'download universal APK',
                                      interval: progress_interval_seconds,
                                      floor: rate_floor_bytes_per_sec,
                                      window: rate_window_samples)
      watchdog.start
      begin
        service.download_generatedapk(PACKAGE, version_code, download_id, download_dest: dest)
      ensure
        watchdog.stop
        dest.io.close
      end
      downloaded = File.exist?(tmp) ? File.size(tmp) : 0
      if downloaded.zero?
        raise EmptyDownloadError, "got 0 bytes from #{host} -- the server closed the connection before any bytes arrived"
      end
      puts "download universal APK from #{host}: attempt complete, #{downloaded} bytes"
      downloaded
    end
    File.rename(tmp, out_path)
  rescue StandardError
    File.delete(tmp) if File.exist?(tmp)
    raise
  end
end

def main(args)
  key_file, version_code, out_path, pin = args
  die 'usage: fetch-play-apk.rb <service-account.json> <versionCode> <out.apk> <play-sha256-pin>' unless key_file && version_code && out_path && pin
  die "service account file not found: #{key_file}" unless File.file?(key_file)
  begin
    version_code = Integer(version_code)
  rescue ArgumentError
    die "versionCode not an integer: #{version_code}"
  end

  scope = 'https://www.googleapis.com/auth/androidpublisher'
  auth = Google::Auth::ServiceAccountCredentials.make_creds(json_key_io: File.open(key_file), scope: scope)
  # Stage 1 of 3: token. The log must separate token / list / download so a
  # stall has an address.
  fetch_token(auth)
  service = configure_client(Google::Apis::AndroidpublisherV3::AndroidPublisherService.new)
  service.authorization = auth

  begin
    groups = fetch_generated_apks(service, version_code)
    die "no generated APKs for versionCode #{version_code}" if groups.empty?

    # Play groups generated APKs BY SIGNING CERTIFICATE (e.g. after a key
    # rotation both the old and new key's sets exist). Select the group whose
    # certificate matches the pinned app-signing key -- never just the first.
    norm = ->(h) { h.to_s.upcase.delete(':') }
    group = groups.find do |g|
      norm.call(g.certificate_sha256_hash) == norm.call(pin) &&
        g.generated_universal_apk && g.generated_universal_apk.download_id
    end
    unless group
      available = groups.map { |g| g.certificate_sha256_hash }.join(', ')
      die "no universal APK for the pinned cert #{pin} (groups: #{available})"
    end

    puts "Play app-signing certificate SHA-256: #{group.certificate_sha256_hash}"
    download_universal_apk(service, version_code, group.generated_universal_apk.download_id, out_path)
  rescue *RETRYABLE_ERRORS, EmptyDownloadError => e
    die "#{e.class}: #{first_line(e)} -- Play API unreachable after #{DEFAULT_ATTEMPTS} attempts"
  rescue StandardError => e
    die "download failed: #{e.message}"
  end
  puts "Fetched Play universal APK for versionCode #{version_code}: #{out_path} (#{File.size(out_path)} bytes)"
end

main(ARGV) if __FILE__ == $PROGRAM_NAME
