package au.com.shiftyjelly.pocketcasts.settings.about

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import au.com.shiftyjelly.pocketcasts.analytics.SourceView
import au.com.shiftyjelly.pocketcasts.compose.AppThemeWithBackground
import au.com.shiftyjelly.pocketcasts.compose.CallOnce
import au.com.shiftyjelly.pocketcasts.compose.bars.ThemedTopAppBar
import au.com.shiftyjelly.pocketcasts.compose.components.HorizontalDivider
import au.com.shiftyjelly.pocketcasts.compose.extensions.contentWithoutConsumedInsets
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.localization.BuildConfig
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.settings.LicensesFragment
import au.com.shiftyjelly.pocketcasts.settings.R
import au.com.shiftyjelly.pocketcasts.settings.components.RowTextButton
import au.com.shiftyjelly.pocketcasts.ui.extensions.getThemeDrawable
import au.com.shiftyjelly.pocketcasts.ui.helper.FragmentHostListener
import au.com.shiftyjelly.pocketcasts.utils.extensions.pxToDp
import au.com.shiftyjelly.pocketcasts.utils.rateUs
import au.com.shiftyjelly.pocketcasts.views.fragments.BaseFragment
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.LegalAndMoreRowType
import com.automattic.eventhorizon.RateUsTappedEvent
import com.automattic.eventhorizon.SettingsAboutInstagramTappedEvent
import com.automattic.eventhorizon.SettingsAboutLegalAndMoreTappedEvent
import com.automattic.eventhorizon.SettingsAboutShareWithFriendsTappedEvent
import com.automattic.eventhorizon.SettingsAboutShownEvent
import com.automattic.eventhorizon.SettingsAboutTwitterTappedEvent
import com.automattic.eventhorizon.SettingsAboutWebsiteTappedEvent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import timber.log.Timber
import au.com.shiftyjelly.pocketcasts.images.R as IR
import au.com.shiftyjelly.pocketcasts.localization.R as LR
import au.com.shiftyjelly.pocketcasts.ui.R as UR

@AndroidEntryPoint
class AboutFragment : BaseFragment() {

    @Inject lateinit var eventHorizon: EventHorizon

    @Inject lateinit var settings: Settings

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ) = contentWithoutConsumedInsets {
        val bottomInset = settings.bottomInset.collectAsStateWithLifecycle(initialValue = 0)
        CallOnce {
            eventHorizon.track(SettingsAboutShownEvent)
        }

        AppThemeWithBackground(theme.activeTheme) {
            AboutPage(
                openFragment = { fragment ->
                    eventHorizon.track(
                        SettingsAboutLegalAndMoreTappedEvent(
                            row = LegalAndMoreRowType.Acknowledgements,
                        ),
                    )
                    (activity as? FragmentHostListener)?.addFragment(fragment)
                },
                onBackPress = { closeFragment() },
                bottomInset = bottomInset.value.pxToDp(LocalContext.current).dp,
                onRateUsClick = {
                    eventHorizon.track(
                        RateUsTappedEvent(
                            source = SourceView.ABOUT.analyticsValue,
                        ),
                    )
                },
                onShareWithFriendsClick = {
                    eventHorizon.track(SettingsAboutShareWithFriendsTappedEvent)
                },
                onWebsiteClick = {
                    eventHorizon.track(SettingsAboutWebsiteTappedEvent)
                },
                onInstagramClick = {
                    eventHorizon.track(SettingsAboutInstagramTappedEvent)
                },
                onXClick = {
                    eventHorizon.track(SettingsAboutTwitterTappedEvent)
                },
                onTermsOfServiceClick = {
                    eventHorizon.track(
                        SettingsAboutLegalAndMoreTappedEvent(
                            row = LegalAndMoreRowType.TermsOfService,
                        ),
                    )
                },
                onPrivacyPolicyClick = {
                    eventHorizon.track(
                        SettingsAboutLegalAndMoreTappedEvent(
                            row = LegalAndMoreRowType.PrivacyPolicy,
                        ),
                    )
                },
            )
        }
    }

    private fun closeFragment() {
        (activity as? FragmentHostListener)?.closeModal(this)
    }
}

@Composable
private fun AboutPage(
    bottomInset: Dp,
    onBackPress: () -> Unit,
    onRateUsClick: () -> Unit,
    onShareWithFriendsClick: () -> Unit,
    onWebsiteClick: () -> Unit,
    onInstagramClick: () -> Unit,
    onXClick: () -> Unit,
    openFragment: (Fragment) -> Unit,
    onTermsOfServiceClick: () -> Unit = {},
    onPrivacyPolicyClick: () -> Unit = {},
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .background(MaterialTheme.theme.colors.primaryUi02),
    ) {
        ThemedTopAppBar(
            title = stringResource(LR.string.settings_title_about),
            onNavigationClick = onBackPress,
        )
        LazyColumn(
            horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = PaddingValues(bottom = bottomInset),
        ) {
            item {
                Image(
                    painter = painterResource(context.getThemeDrawable(UR.attr.logo_title_vertical)),
                    contentDescription = stringResource(LR.string.settings_app_icon),
                    modifier = Modifier.padding(top = 56.dp),
                )
            }
            item {
                Text(
                    text = stringResource(LR.string.settings_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString()),
                    style = MaterialTheme.typography.body1,
                    modifier = Modifier.padding(top = 8.dp),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.theme.colors.primaryText02,
                )
            }
            item {
                Text(
                    text = stringResource(LR.string.settings_build_date, stringResource(R.string.build_date)),
                    style = MaterialTheme.typography.body1,
                    modifier = Modifier.padding(top = 4.dp),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.theme.colors.primaryText02,
                )
            }
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(top = 56.dp, bottom = 8.dp),
                )
            }
            item {
                RowTextButton(
                    text = stringResource(LR.string.settings_about_rate_us),
                    onClick = {
                        onRateUsClick()
                        rateUs(context)
                    },
                )
            }
            item {
                RowTextButton(
                    text = stringResource(LR.string.settings_about_share_with_friends),
                    onClick = {
                        onShareWithFriendsClick()
                        shareWithFriends(context)
                    },
                )
            }
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            }
            item {
                RowTextButton(
                    text = stringResource(LR.string.settings_about_website),
                    secondaryText = "pocketcasts.com",
                    onClick = {
                        onWebsiteClick()
                        openUrl("https://www.pocketcasts.com", context)
                    },
                )
            }
            item {
                RowTextButton(
                    text = stringResource(LR.string.settings_about_instagram),
                    secondaryText = "@pocketcasts",
                    onClick = {
                        onInstagramClick()
                        openUrl("https://www.instagram.com/pocketcasts/", context)
                    },
                )
            }
            item {
                RowTextButton(
                    text = stringResource(LR.string.settings_about_x),
                    secondaryText = "@pocketcasts",
                    onClick = {
                        onXClick()
                        openUrl("https://x.com/pocketcasts", context)
                    },
                )
            }
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            }
            item {
                LegalAndMoreRow(onTermsOfServiceClick, onPrivacyPolicyClick, openFragment)
            }
            item {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun LegalAndMoreRow(
    termsOfService: () -> Unit,
    privacyPolicy: () -> Unit,
    openFragment: (Fragment) -> Unit,
) {
    val context = LocalContext.current
    var legalExpanded by rememberSaveable { mutableStateOf(false) }
    val target = if (legalExpanded) 360f else 180f
    val rotation by animateFloatAsState(target)
    Row(
        modifier = Modifier
            .clickable { legalExpanded = !legalExpanded }
            .fillMaxWidth()
            .padding(all = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(LR.string.settings_about_legal),
            fontSize = 17.sp,
            color = MaterialTheme.theme.colors.primaryText01,
        )
        Image(
            painter = painterResource(R.drawable.row_expand_arrow),
            contentDescription = stringResource(if (legalExpanded) LR.string.expanded else LR.string.collapsed),
            colorFilter = ColorFilter.tint(MaterialTheme.theme.colors.primaryText02),
            modifier = Modifier.rotate(rotation),
        )
    }
    AnimatedVisibility(visible = legalExpanded) {
        Column {
            RowTextButton(
                text = stringResource(LR.string.settings_about_terms_of_serivce),
                onClick = {
                    termsOfService()
                    openUrl(Settings.INFO_TOS_URL, context)
                },
            )
            RowTextButton(
                text = stringResource(LR.string.settings_about_privacy_policy),
                onClick = {
                    privacyPolicy()
                    openUrl(Settings.INFO_PRIVACY_URL, context)
                },
            )
            RowTextButton(
                text = stringResource(LR.string.settings_about_acknowledgements),
                onClick = { openFragment(LicensesFragment()) },
            )
        }
    }
}

private fun shareWithFriends(context: Context) {
    val intent = Intent(Intent.ACTION_SEND)
    intent.type = "text/plain"
    intent.putExtra(Intent.EXTRA_TEXT, context.getString(LR.string.settings_about_share_with_friends_message))
    try {
        context.startActivity(Intent.createChooser(intent, context.getString(LR.string.share)))
    } catch (e: IllegalStateException) {
        // Not attached to activity anymore
    }
}

private fun openUrl(url: String, context: Context) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    } catch (e: Exception) {
        Timber.i("Failed to open url $url")
    }
}

@Preview
@Composable
private fun AboutPagePreview() {
    AboutPage(
        onBackPress = {},
        bottomInset = 0.dp,
        openFragment = {},
        onRateUsClick = {},
        onShareWithFriendsClick = {},
        onWebsiteClick = {},
        onInstagramClick = {},
        onXClick = {},
    )
}
