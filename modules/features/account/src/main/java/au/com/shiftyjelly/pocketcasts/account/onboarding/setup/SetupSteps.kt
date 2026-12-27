package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.foundation.background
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.compose.components.TextP40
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
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = SetupDesign.noTracking,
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
            Text(
                text = if (externalMicrophoneName.isBlank()) {
                    stringResource(L10nR.string.onboarding_setup_headset_connected)
                } else {
                    stringResource(L10nR.string.onboarding_setup_headset_connected_named, externalMicrophoneName)
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = SetupDesign.noTracking,
                color = SetupDesign.headlineColor,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        } else {
            SetupPanel(
                label = stringResource(L10nR.string.onboarding_setup_headset_waiting),
            ) {
                SetupPanelText(text = stringResource(L10nR.string.onboarding_setup_headset_waiting_body))
            }

            SetupBodyText(
                text = stringResource(L10nR.string.onboarding_setup_headset_no_mic_hint),
                modifier = Modifier.padding(top = 20.dp),
            )
        }

        Spacer(Modifier.weight(1f))

        if (externalMicrophoneName != null) {
            SetupCta(
                text = stringResource(L10nR.string.onboarding_setup_continue),
                onClick = onContinue,
            )
        } else {
            SetupAlt(
                text = stringResource(L10nR.string.onboarding_setup_listen_without_voice),
                onClick = onListenWithoutVoice,
            )
        }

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

        Spacer(Modifier.height(20.dp))

        SetupNumberedPoint(
            number = 2,
            title = stringResource(L10nR.string.onboarding_setup_microphone_on_device_title),
            body = stringResource(L10nR.string.onboarding_setup_microphone_on_device),
        )

        Spacer(Modifier.height(20.dp))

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

                    Spacer(Modifier.height(14.dp))

                    SetupDownloadProgress(fraction = (downloadPercent ?: 0) / 100f)
                }
            } else {
                SetupPanelText(text = "\u201CAuris\u201D")

                if (showsListeningWave) {
                    Spacer(Modifier.height(24.dp))

                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                        SetupListeningWave(reduceMotion = reduceMotion, color = SetupDesign.panelText)
                    }
                }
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
                fontSize = 15.sp,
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
private fun SetupHeadline(text: String, modifier: Modifier = Modifier) {    TextP40(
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
        letterSpacing = SetupDesign.noTracking,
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
        letterSpacing = SetupDesign.noTracking,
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
            .padding(16.dp),
    ) {
        Text(
            text = label,
            fontSize = SetupDesign.panelLabelSize,
            fontWeight = FontWeight.Bold,
            letterSpacing = SetupDesign.noTracking,
            color = SetupDesign.panelLabel,
        )

        Spacer(Modifier.height(36.dp))

        content()

        Spacer(Modifier.height(36.dp))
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
            letterSpacing = SetupDesign.noTracking,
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
            letterSpacing = SetupDesign.noTracking,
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
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = SetupDesign.noTracking,
                color = SetupDesign.rowTitle,
            )
        }

        Spacer(Modifier.size(16.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = SetupDesign.noTracking,
                color = SetupDesign.rowTitle,
            )

            SetupBodyText(
                text = body,
                modifier = Modifier.padding(top = 4.dp),
                fontSize = 15.sp,
            )
        }
    }
}
