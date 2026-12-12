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

PACKAGE = 'fm.auris'.freeze

# Errors that mean "the link dropped mid-call" -- retry these. Permanent
# protocol failures (4xx/5xx that the client itself surfaces as ClientError /
# ServerError/ServerError-like) are NOT retried here: the client's own retry
# handles transient HTTP statuses, and a 4xx will never succeed on a retry.
# A connection that dies before the first byte still "succeeds" at the HTTP
# layer with a zero-byte file; that is the same dropped link and must retry
# A 0-byte body MUST be in the retried set: aborting on attempt 1 would make
# one unlucky connection fatal.
class EmptyDownloadError < StandardError; end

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
].freeze

DEFAULT_ATTEMPTS = 3
DEFAULT_BACKOFF_SECONDS = [2, 8].freeze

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
def configure_client(service)
  service.client_options.open_timeout_sec = 20
  service.client_options.read_timeout_sec = 60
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
def with_retry(label, attempts: DEFAULT_ATTEMPTS, backoff: DEFAULT_BACKOFF_SECONDS)
  (1..attempts).each do |attempt|
    begin
      result = yield(attempt)
    rescue *RETRYABLE_ERRORS => e
      if attempt == attempts
        warn "#{label}: attempt #{attempt}/#{attempts} failed (#{e.class}: #{first_line(e)}) -- giving up"
        raise
      end
      wait_seconds = backoff[attempt - 1] || backoff.last || 0
      warn "#{label}: attempt #{attempt}/#{attempts} failed (#{e.class}: #{first_line(e)}); retrying in #{wait_seconds}s"
      sleep(wait_seconds)
    else
      puts "#{label}: attempt #{attempt}/#{attempts} ok"
      return result
    end
  end
end

def api_host(service)
  URI(service.root_url.to_s).host rescue nil
end

def fetch_generated_apks(service, version_code, attempts: DEFAULT_ATTEMPTS, backoff: DEFAULT_BACKOFF_SECONDS)
  host = api_host(service)
  with_retry("listing generated APKs from #{host}", attempts: attempts, backoff: backoff) do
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
  end

  def write(*args)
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

# Downloads to <out_path>.part and renames on success, so a killed or failed
# attempt never leaves a partial file at the real path. An empty body is the
# dropped-connection signature and retries like any other reset.
def download_universal_apk(service, version_code, download_id, out_path, attempts: DEFAULT_ATTEMPTS, backoff: DEFAULT_BACKOFF_SECONDS)
  tmp = "#{out_path}.part"
  host = api_host(service)
  begin
    with_retry("downloading universal APK from #{host}", attempts: attempts, backoff: backoff) do
      dest = ByteCountingDest.new(File.open(tmp, 'wb'), 'download universal APK')
      begin
        service.download_generatedapk(PACKAGE, version_code, download_id, download_dest: dest)
      ensure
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
  with_retry('fetching token from oauth2.googleapis.com', attempts: DEFAULT_ATTEMPTS, backoff: DEFAULT_BACKOFF_SECONDS) do
    auth.fetch_access_token!
  end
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
