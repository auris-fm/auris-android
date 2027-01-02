package au.com.shiftyjelly.pocketcasts.crashlogging.feedback

import au.com.shiftyjelly.pocketcasts.crashlogging.LocaleProvider
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.ITransportFactory
import io.sentry.Sentry
import io.sentry.SentryEnvelope
import io.sentry.SentryItemType
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroid
import io.sentry.transport.ITransport
import io.sentry.transport.NoOpTransport
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The feedback report as the SDK actually builds and hands it to a transport: the one place
 * the spec's "envelope carries only these fields" and "the tags live on that report only"
 * can be checked without a Sentry server (feedback-and-error-triage.md, What the apps send).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class SentryFeedbackSenderTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private val envelopes = mutableListOf<SentryEnvelope>()
    private lateinit var logDir: File
    private lateinit var sender: SentryFeedbackSender

    @Before
    fun setUp() {
        logDir = tempDir.newFolder("logs")
        envelopes.clear()
        SentryAndroid.init(
            RuntimeEnvironment.getApplication(),
        ) { options ->
            options.dsn = "https://public@example.com/1"
            options.cacheDirPath = tempDir.newFolder("cache").absolutePath
            options.isEnableAutoSessionTracking = false
            options.isEnableUncaughtExceptionHandler = false
            options.isEnableShutdownHook = false
            options.setTransportFactory(
                ITransportFactory { _, _ ->
                    object : ITransport by NoOpTransport.getInstance() {
                        override fun send(envelope: SentryEnvelope, hint: Hint) {
                            synchronized(envelopes) { envelopes += envelope }
                        }
                    }
                },
            )
        }
        SentryReportOptions.apply(Sentry.getCurrentScopes().options)
        sender = SentryFeedbackSender(logDirectory = logDir, localeProvider = LocaleProvider { Locale.forLanguageTag("de-DE") })
    }

    @After
    fun tearDown() {
        Sentry.close()
    }

    /** The feedback report is the envelope's first item, a serialized event with the feedback in its contexts. */
    private fun feedbackReport(envelope: SentryEnvelope): JSONObject {
        val feedbackItem = envelope.items.first()
        assertEquals(SentryItemType.Feedback, feedbackItem.header.type)
        return JSONObject(String(feedbackItem.data, Charsets.UTF_8))
    }

    @Test
    fun `a voice feedback report carries the voice_feedback source tag and the same attachment`() {
        // voice-intents.md > feedback: a confirmed voice send goes through the form's path with the
        // redacted log attached and `source: voice_feedback` instead of `help_feedback`.
        File(logDir, "debug.log").writeText("I 29/12 10:00:00.000 ordinary line\n")

        val result = sender.send("The player stops after a while", FeedbackSender.SOURCE_VOICE_FEEDBACK)

        assertEquals(FeedbackSendResult.ACCEPTED, result)
        val envelope = envelopes.single()
        val items = envelope.items.toList()
        assertEquals(listOf(SentryItemType.Feedback, SentryItemType.Attachment), items.map { it.header.type })
        val report = feedbackReport(envelope)
        assertEquals("voice_feedback", report.getJSONObject("tags").getString("source"))
        assertEquals(
            "The player stops after a while",
            report.getJSONObject("contexts").getJSONObject("feedback").getString("message"),
        )
    }

    @Test
    fun `an accepted feedback carries the message, the two tags and the redacted log`() {
        File(logDir, "debug.log").writeText(
            "I 29/12 10:00:00.000 request with Bearer abcDEF123456 to merlin@example.com\n" +
                "W 29/12 10:00:01.000 token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.AbC_dEf-1234 expired\n",
        )

        val result = sender.send("The app crashes on launch")

        assertEquals(FeedbackSendResult.ACCEPTED, result)
        val envelope = envelopes.single()
        val items = envelope.items.toList()
        assertEquals(listOf(SentryItemType.Feedback, SentryItemType.Attachment), items.map { it.header.type })

        val report = feedbackReport(envelope)
        assertFalse("the feedback report drops the sending thread's stack traces", report.has("threads"))
        assertFalse("the feedback report drops the device's install id", report.getJSONObject("contexts").getJSONObject("device").has("id"))
        val feedback = report.getJSONObject("contexts").getJSONObject("feedback")
        assertEquals(setOf("message"), feedback.fieldNames())
        assertEquals("The app crashes on launch", feedback.getString("message"))

        val tags = report.getJSONObject("tags")
        assertEquals("help_feedback", tags.getString("source"))
        assertEquals("de-DE", tags.getString("app_language"))
        assertEquals(
            "only the two tags and what the SDK adds itself",
            setOf("source", "app_language") + tags.fieldNames().filter { it in SDK_DIAGNOSTIC_TAGS },
            tags.fieldNames(),
        )

        val attachment = items[1]
        assertTrue(
            attachment.header.fileName!!.matches(Regex("android-1\\.0-9475-\\d{8}T\\d{4}Z\\.log")),
        )
        val text = String(attachment.data, Charsets.UTF_8)
        assertTrue(text.contains("[REDACTED]"))
        assertFalse(text.contains("abcDEF123456"))
        assertFalse(text.contains("merlin@example.com"))
        assertFalse(text.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(text.contains("request with Bearer [REDACTED] to [REDACTED]"))
    }

    @Test
    fun `the attachments are named android-version-build-utc minute log`() {
        val now = Instant.now().atOffset(ZoneOffset.UTC)
        val expected = "android-1.0-9475-" + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").format(now) + ".log"

        sender.send("hello")

        val fileName = envelopes.single().items.toList()[1].header.fileName
        assertEquals(expected, fileName)
    }

    @Test
    fun `a crash after a feedback carries neither tag, no empty user and keeps its breadcrumbs`() {
        Sentry.addBreadcrumb(Breadcrumb().apply { message = "opened Help & feedback" })
        sender.send("first the feedback")
        envelopes.clear()

        Sentry.captureException(RuntimeException("boom"))

        val crashEvent = envelopes.single().items.first { it.header.type == SentryItemType.Event }.getEvent(Sentry.getCurrentScopes().options.serializer)!!
        val tags = crashEvent.tags.orEmpty()
        assertFalse(tags.containsKey("source"))
        assertFalse(tags.containsKey("app_language"))
        assertTrue("the signed-out empty user stayed on the scope", crashEvent.user?.id != "")
        assertTrue(crashEvent.breadcrumbs.orEmpty().any { it.message == "opened Help & feedback" })
        assertTrue("a crash keeps the device id", crashEvent.contexts.device?.id != null)
    }

    @Test
    fun `the feedback report carries no breadcrumbs and no attachments besides the log`() {
        Sentry.addBreadcrumb(Breadcrumb().apply { message = "opened Help & feedback" })

        sender.send("no breadcrumbs please")

        val envelope = envelopes.single()
        assertEquals(listOf(SentryItemType.Feedback, SentryItemType.Attachment), envelope.items.toList().map { it.header.type })
        val report = feedbackReport(envelope)
        assertFalse("feedback must not carry breadcrumbs", report.has("breadcrumbs") && report.optJSONArray("breadcrumbs")!!.length() > 0)
    }

    @Test
    fun `a signed-in feedback carries the Auris account id as the Sentry user and no email or name`() {
        Sentry.configureScope { scope ->
            scope.user = io.sentry.protocol.User().apply { id = "5a1c2e7d-account" }
        }

        sender.send("signed in")

        val user = feedbackReport(envelopes.single()).getJSONObject("user")
        assertEquals(setOf("id"), user.fieldNames())
        assertEquals("5a1c2e7d-account", user.getString("id"))

        envelopes.clear()
        Sentry.captureException(RuntimeException("boom"))
        val crashEvent = envelopes.single().items.first { it.header.type == SentryItemType.Event }
            .getEvent(Sentry.getCurrentScopes().options.serializer)!!
        assertEquals("the scope user is still the account", "5a1c2e7d-account", crashEvent.user?.id)
    }

    @Test
    fun `a signed-out feedback carries no account and no contact details`() {
        sender.send("signed out")

        val report = feedbackReport(envelopes.single())
        val user = report.optJSONObject("user")
        if (user != null) {
            // Sentry Android fills the per-install id for any event without a user; it is never the account.
            assertEquals(setOf("id"), user.fieldNames())
        }
    }

    @Test
    fun `feedback is sent while automatic crash reporting drops error events`() {
        // The crash reporting library's gate: beforeSend returns null when crash reporting is off.
        Sentry.close()
        SentryAndroid.init(RuntimeEnvironment.getApplication()) { options ->
            options.dsn = "https://public@example.com/1"
            options.cacheDirPath = tempDir.newFolder("cache-off").absolutePath
            options.isEnableAutoSessionTracking = false
            options.isEnableUncaughtExceptionHandler = false
            options.isEnableShutdownHook = false
            options.beforeSend = SentryOptions.BeforeSendCallback { _, _ -> null }
            options.setTransportFactory(
                ITransportFactory { _, _ ->
                    object : ITransport by NoOpTransport.getInstance() {
                        override fun send(envelope: SentryEnvelope, hint: Hint) {
                            synchronized(envelopes) { envelopes += envelope }
                        }
                    }
                },
            )
        }
        SentryReportOptions.apply(Sentry.getCurrentScopes().options)

        Sentry.captureException(RuntimeException("dropped before"))
        assertEquals(FeedbackSendResult.ACCEPTED, sender.send("still sent"))
        Sentry.captureException(RuntimeException("dropped after"))

        assertEquals(1, envelopes.size)
        assertEquals("still sent", feedbackReport(envelopes.single()).getJSONObject("contexts").getJSONObject("feedback").getString("message"))
    }

    @Test
    fun `an SDK that is not running refuses the report`() {
        Sentry.close()

        assertEquals(FeedbackSendResult.REFUSED, sender.send("no sdk"))
        assertTrue(envelopes.isEmpty())
    }

    @Test
    fun `an SDK initialized with a blank DSN refuses the report`() {
        // The staging debug build: no secret.properties on the build machine, so SENTRY_DSN is
        // blank and the crash-logging library starts (or leaves) the SDK disabled. Nothing can
        // go anywhere; the app must speak the failed line, never "sent".
        Sentry.close()
        SentryAndroid.init(RuntimeEnvironment.getApplication()) { options -> options.dsn = "" }

        assertEquals(FeedbackSendResult.REFUSED, sender.send("nothing can send this"))
        assertTrue(envelopes.isEmpty())
    }

    private fun JSONObject.fieldNames(): Set<String> = keys().asSequence().toSet()

    private companion object {
        // The Sentry Android SDK's own diagnostics on every event; none of them is ours.
        val SDK_DIAGNOSTIC_TAGS = setOf("isSideLoaded", "installerStore")
    }
}
