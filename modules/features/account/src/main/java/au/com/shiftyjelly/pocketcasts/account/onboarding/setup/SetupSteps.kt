package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.compose.components.TextP40
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import java.util.Locale
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * Step 1 — headset. Checks for an external microphone on its own and shows the name once one
 * connects; without one, "Listen without voice" goes straight to the account step. On a phone
 * whose language has no voice support the step shows the language offer instead of the headset
 * check until a language is chosen.
 */
@Composable
fun SetupHeadsetStep(
    externalMicrophoneName: String?,
    offerShows: Boolean,
    offerLanguages: List<String>,
    onChooseLanguage: (String) -> Unit,
    onContinue: () -> Unit,
    onListenWithoutVoice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (offerShows) {
        Column(
            modifier = modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(1f))

            Text(
                text = stringResource(L10nR.string.onboarding_language_offer_line),
                fontSize = SetupDesign.offerLineSize,
                fontWeight = FontWeight.Medium,
                color = SetupDesign.bodyColor,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )

            Spacer(Modifier.height(16.dp))

            offerLanguages.chunked(2).forEach { rowLanguages ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                ) {
                    rowLanguages.forEach { language ->
                        Box(modifier = Modifier.weight(1f)) {
                            RowButton(
                                text = Locale.forLanguageTag(language).displayLanguage,
                                onClick = { onChooseLanguage(language) },
                                includePadding = false,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (rowLanguages.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            SetupAlt(
                text = stringResource(L10nR.string.onboarding_setup_listen_without_voice),
                onClick = onListenWithoutVoice,
            )
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(8.dp))

        SetupHeadline(text = stringResource(L10nR.string.onboarding_setup_headset_title))

        SetupBodyText(
            text = stringResource(L10nR.string.onboarding_setup_headset_body),
            modifier = Modifier.padding(top = 12.dp),
        )

        Spacer(Modifier.height(24.dp))

        if (externalMicrophoneName != null) {
            // Connected: the panel is just the caption ("name · Connected"), per the iOS 171 flow.
            SetupPanel(
                label = if (externalMicrophoneName.isBlank()) {
                    stringResource(L10nR.string.onboarding_setup_headset_connected)
                } else {
                    stringResource(L10nR.string.onboarding_setup_headset_connected_named, externalMicrophoneName)
                },
            ) { }
        } else {
            SetupPanel(
                label = stringResource(L10nR.string.onboarding_setup_headset_waiting),
            ) {
                SetupPanelText(text = stringResource(L10nR.string.onboarding_setup_headset_waiting_body))
            }
        }

        SetupBodyText(
            text = stringResource(L10nR.string.onboarding_setup_headset_no_mic_hint),
            modifier = Modifier.padding(top = 20.dp),
        )

        Spacer(Modifier.weight(1f))

        if (externalMicrophoneName != null) {
            SetupCta(
                text = stringResource(L10nR.string.onboarding_setup_continue),
                onClick = onContinue,
            )
        }

        SetupAlt(
            text = stringResource(L10nR.string.onboarding_setup_listen_without_voice),
            onClick = onListenWithoutVoice,
        )

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Step 2 — microphone. Says what the microphone is used for, then asks the system only on tap.
 */
@Composable
fun SetupMicrophoneStep(
    onAllowTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(8.dp))

        SetupHeadline(text = stringResource(L10nR.string.onboarding_setup_microphone_title))

        SetupBodyText(
            text = stringResource(L10nR.string.onboarding_setup_microphone_body),
            modifier = Modifier.padding(top = 12.dp),
        )

        Spacer(Modifier.height(24.dp))

        SetupNumberedPoint(
            number = 1,
            title = stringResource(L10nR.string.onboarding_setup_microphone_external_title),
            body = stringResource(L10nR.string.onboarding_setup_microphone_external),
        )

        Spacer(Modifier.height(SetupDesign.rowGap))

        SetupNumberedPoint(
            number = 2,
            title = stringResource(L10nR.string.onboarding_setup_microphone_on_device_title),
            body = stringResource(L10nR.string.onboarding_setup_microphone_on_device),
        )

        Spacer(Modifier.height(SetupDesign.rowGap))

        SetupNumberedPoint(
            number = 3,
            title = stringResource(L10nR.string.onboarding_setup_microphone_router_title),
            body = stringResource(L10nR.string.onboarding_setup_microphone_router),
        )

        Spacer(Modifier.weight(1f))

        SetupCta(
            text = stringResource(L10nR.string.onboarding_setup_allow_microphone),
            onClick = onAllowTap,
        )

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Step 3 — the wake word. Says "Auris" and watches for the wave while the microphone listens;
 * hearing the name confirms it and shows "Continue", which is the only way to step 4. While the
 * models are still downloading, the download's progress sits under "I heard you" with the note
 * that voice finishes getting ready in the background.
 */
@Composable
fun SetupWakeWordStep(
    externalMicrophoneName: String?,
    didHearYou: Boolean,
    retryHintShown: Boolean,
    showsListeningWave: Boolean,
    downloadReady: Boolean,
    downloadPercent: Int?,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(8.dp))

        SetupHeadline(
            text = if (didHearYou) {
                stringResource(L10nR.string.onboarding_setup_heard_you)
            } else {
                stringResource(L10nR.string.onboarding_setup_wake_title)
            },
        )

        SetupBodyText(
            text = if (didHearYou) {
                stringResource(L10nR.string.onboarding_setup_heard_confirmation)
            } else {
                stringResource(L10nR.string.onboarding_setup_wake_body)
            },
            modifier = Modifier.padding(top = 12.dp),
        )

        Spacer(Modifier.height(24.dp))

        SetupPanel(
            label = when {
                didHearYou -> "✓ " + stringResource(L10nR.string.onboarding_setup_wake_word_detected)

                externalMicrophoneName != null ->
                    stringResource(L10nR.string.onboarding_setup_headset_connected_named, externalMicrophoneName)

                else -> stringResource(L10nR.string.onboarding_setup_headset_waiting)
            },
        ) {
            if (didHearYou) {
                if (!downloadReady) {
                    SetupPanelText(text = stringResource(L10nR.string.onboarding_voice_getting_ready_progress, downloadPercent ?: 0))

                    Spacer(Modifier.height(SetupDesign.panelBarGap))

                    SetupDownloadProgress(fraction = (downloadPercent ?: 0) / 100f)
                }

                if (showsListeningWave) {
                    Spacer(Modifier.height(SetupDesign.panelWaveGap))

                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                        SetupListeningWave(reduceMotion = reduceMotion, color = SetupDesign.panelText)
                    }
                }
            } else {
                SetupPanelText(text = stringResource(L10nR.string.onboarding_setup_wake_prompt))
            }
        }

        if (didHearYou && !downloadReady) {
            SetupBodyText(
                text = stringResource(L10nR.string.onboarding_setup_wake_go_on_while_downloading),
                modifier = Modifier.padding(top = 12.dp),
            )
        }

        if (retryHintShown && !didHearYou) {
            SetupBodyText(
                text = stringResource(L10nR.string.onboarding_setup_wake_hint),
                modifier = Modifier.padding(top = 16.dp),
                fontSize = SetupDesign.retryHintSize,
            )
        }

        Spacer(Modifier.weight(1f))

        if (didHearYou) {
            SetupCta(
                text = stringResource(L10nR.string.onboarding_setup_continue),
                onClick = onContinue,
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}

/** The design's headline style: large, regular weight, navy. */
@Composable
private fun SetupHeadline(text: String, modifier: Modifier = Modifier) {
    TextP40(
        text = text,
        color = SetupDesign.headlineColor,
        fontSize = SetupDesign.headlineSize,
        lineHeight = SetupDesign.headlineLineHeight,
        fontWeight = SetupDesign.headlineWeight,
        letterSpacing = SetupDesign.headlineTracking,
        modifier = modifier,
    )
}

@Composable
private fun SetupBodyText(
    text: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = SetupDesign.bodySize,
) {
    Text(
        text = text,
        fontSize = fontSize,
        lineHeight = SetupDesign.bodyLineHeight,
        color = SetupDesign.bodyColor,
        modifier = modifier,
    )
}

/** The panel's big line: 23sp/600 in the pale screen cream. */
@Composable
private fun SetupPanelText(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = SetupDesign.panelTextSize,
        fontWeight = SetupDesign.panelTextWeight,
        lineHeight = SetupDesign.panelTextLineHeight,
        color = SetupDesign.panelText,
        modifier = modifier,
    )
}

/** The download's progress bar inside the panel: pale fill on a translucent track. */
@Composable
private fun SetupDownloadProgress(fraction: Float, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(SetupDesign.progressHeight)
            .clip(RoundedCornerShape(SetupDesign.progressHeight / 2))
            .background(SetupDesign.progressTrack),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction)
                .height(SetupDesign.progressHeight)
                .clip(RoundedCornerShape(SetupDesign.progressHeight / 2))
                .background(SetupDesign.progressFill),
        )
    }
}

/**
 * The dark demo panel: a rounded navy box whose pale label names what it shows, with the slot
 * holding the content ("When the mic connects…", the wave, the download progress).
 */
@Composable
private fun SetupPanel(
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(SetupDesign.panelRadius))
            .background(SetupDesign.panel)
            .padding(SetupDesign.panelPadding),
    ) {
        Text(
            text = label,
            fontSize = SetupDesign.panelLabelSize,
            fontWeight = FontWeight.Bold,
            color = SetupDesign.panelLabel,
        )

        Spacer(Modifier.height(SetupDesign.panelLabelGap))

        content()

        Spacer(Modifier.height(SetupDesign.panelLabelGap))
    }
}

/** The design's pill button: full width, navy, white label. */
@Composable
private fun SetupCta(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(SetupDesign.ctaRadius))
            .background(SetupDesign.panel)
            .clickable(onClick = onClick),
    ) {
        Text(
            text = text,
            fontSize = SetupDesign.ctaSize,
            fontWeight = SetupDesign.ctaWeight,
            color = Color.White,
        )
    }
}

/** The design's secondary action: a centred navy text link under the primary button. */
@Composable
private fun SetupAlt(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
    ) {
        Text(
            text = text,
            fontSize = SetupDesign.altSize,
            fontWeight = SetupDesign.altWeight,
            color = SetupDesign.altColor,
        )
    }
}

/** One numbered point of the microphone step: pale circle, navy number, bold title, body. */
@Composable
private fun SetupNumberedPoint(
    number: Int,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier.fillMaxWidth()) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(SetupDesign.numCircle),
        ) {
            Text(
                text = number.toString(),
                fontSize = SetupDesign.rowSize,
                fontWeight = FontWeight.Bold,
                color = SetupDesign.rowTitle,
            )
        }

        Spacer(Modifier.size(SetupDesign.rowTextGap))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = SetupDesign.rowSize,
                fontWeight = FontWeight.Bold,
                color = SetupDesign.rowTitle,
            )

            SetupBodyText(
                text = body,
                modifier = Modifier.padding(top = SetupDesign.rowBodyGap),
            )
        }
    }
}

/**
 * Step 4 — the optional account. The design's "Sign in to ask": an example question on pale
 * blue, the guest line, and the terms line above the sign-in choices. Google first (the
 * platform provider; no Apple on Android), email second (it opens the account module's
 * [SignInPage] in place), "Continue as guest" last — guest access opens the player.
 */
@Composable
fun SetupAccountStep(
    googleSignIn: @Composable () -> Unit,
    onContinueWithEmail: () -> Unit,
    onContinueAsGuest: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        SetupHeadline(text = stringResource(L10nR.string.onboarding_sign_in_to_ask))

        SetupBodyText(
            text = stringResource(L10nR.string.onboarding_setup_account_lead),
            modifier = Modifier.padding(top = 12.dp, bottom = 20.dp),
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(SetupDesign.asideRadius))
                .background(SetupDesign.numCircle)
                .padding(horizontal = 20.dp, vertical = 18.dp),
        ) {
            Text(
                text = stringResource(L10nR.string.onboarding_setup_account_example_question),
                fontSize = SetupDesign.asideSize,
                lineHeight = SetupDesign.asideLineHeight,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.5).sp,
                color = SetupDesign.rowTitle,
            )
        }

        SetupBodyText(
            text = stringResource(L10nR.string.onboarding_setup_account_no_account),
            modifier = Modifier.padding(top = 24.dp),
        )

        SetupTermsLine(modifier = Modifier.padding(top = 16.dp))

        Spacer(Modifier.weight(1f))

        googleSignIn()

        SetupProvider(
            text = stringResource(L10nR.string.onboarding_login_continue_with_email),
            onClick = onContinueWithEmail,
            modifier = Modifier.padding(top = 10.dp),
        )

        SetupAlt(
            text = stringResource(L10nR.string.onboarding_setup_account_guest),
            onClick = onContinueAsGuest,
        )
    }
}

/** The sign-in choices' agreement line: 18+, account creation on first sign-in, terms and privacy. */
@Composable
private fun SetupTermsLine(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val termsTag = stringResource(L10nR.string.profile_terms_of_use)
    val privacyTag = stringResource(L10nR.string.profile_privacy_policy)
    val sentence = stringResource(L10nR.string.onboarding_setup_account_terms)
    val linkStyle = TextLinkStyles(style = SpanStyle(color = SetupDesign.altColor))

    fun linkedTag(url: String, tag: String): AnnotatedString = buildAnnotatedString {
        withLink(
            LinkAnnotation.Url(url, linkStyle) { context.openUrl(url) },
        ) { append(tag) }
    }

    val termsRange = sentence.indexOf(termsTag).takeIf { it >= 0 }?.let { it until it + termsTag.length }
    val privacyRange = sentence.indexOf(privacyTag).takeIf { it >= 0 }?.let { it until it + privacyTag.length }

    val text = if (termsRange != null && privacyRange != null) {
        buildAnnotatedString {
            // One naming throughout: the linked documents are the words inside the sentence.
            val ranges = listOf(
                termsRange to Settings.INFO_TOS_URL,
                privacyRange to Settings.INFO_PRIVACY_URL,
            ).sortedBy { it.first.first }
            var cursor = 0
            for ((range, url) in ranges) {
                append(sentence.substring(cursor, range.first))
                withLink(LinkAnnotation.Url(url, linkStyle) { context.openUrl(url) }) {
                    append(sentence.substring(range))
                }
                cursor = range.last + 1
            }
            append(sentence.substring(cursor))
        }
    } else {
        // A translation that doesn't embed the names: sentence, then the linked names.
        buildAnnotatedString {
            append(sentence)
            append(" \u00B7 ")
            append(linkedTag(Settings.INFO_TOS_URL, termsTag))
            append(" \u00B7 ")
            append(linkedTag(Settings.INFO_PRIVACY_URL, privacyTag))
        }
    }
    Text(
        text = text,
        fontSize = SetupDesign.termsSize,
        lineHeight = SetupDesign.bodyLineHeight,
        color = SetupDesign.bodyColor,
        modifier = modifier,
    )
}

/** The design's bordered provider button: hairline blue on the screen cream, centred label. */
@Composable
private fun SetupProvider(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(SetupDesign.ctaRadius))
            .border(1.dp, SetupDesign.barTrack, RoundedCornerShape(SetupDesign.ctaRadius))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = text,
            fontSize = SetupDesign.ctaSize,
            fontWeight = SetupDesign.altWeight,
            color = SetupDesign.rowTitle,
        )
    }
}

private fun Context.openUrl(url: String) {
    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}
