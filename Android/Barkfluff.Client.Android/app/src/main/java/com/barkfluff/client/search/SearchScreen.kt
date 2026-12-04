package com.barkfluff.client.search

import android.app.Activity
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import com.google.android.material.loadingindicator.LoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import com.barkfluff.client.R
import com.barkfluff.client.badges.PrimaryBadgeIcon
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.FederatedUserProfile
import com.barkfluff.client.utils.isAvatarUrl
import com.barkfluff.client.view.AvatarView

@Composable
fun SearchScreen(
    isPrivateMode: Boolean,
    uiState: SearchUiState,
    isActionInProgress: Boolean,
    onQueryChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    onRetry: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
    onUserClick: (SearchUser) -> Unit,
    onRecentUserLongClick: (SearchUser) -> Unit,
    getAvatarUrl: suspend (String) -> String?,
    onFederatedUserClick: (FederatedUserProfile) -> Unit = {},
) {
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(focusRequester) {
        withFrameNanos { }
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        color = searchBackgroundColor(),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            SearchHeader(
                query = uiState.query,
                placeholder = if (isPrivateMode) {
                    stringResourceCompat(R.string.search_private_hint)
                } else {
                    stringResourceCompat(R.string.search_users_hint)
                },
                focusRequester = focusRequester,
                onQueryChanged = onQueryChanged,
                onSubmit = onSubmit,
                onClear = onClear,
                onBack = onBack
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) {
                SearchPhaseTransition(uiState.phase) { phase ->
                    SearchPhaseContent(
                        phase = phase,
                        isPrivateMode = isPrivateMode,
                        uiState = uiState,
                        isActionInProgress = isActionInProgress,
                        onRetry = onRetry,
                        onUserClick = onUserClick,
                        onRecentUserLongClick = onRecentUserLongClick,
                        onFederatedUserClick = onFederatedUserClick,
                        getAvatarUrl = getAvatarUrl
                    )
                }
            }
        }
    }
}

@Composable
internal fun SearchHeader(
    query: String,
    placeholder: String,
    focusRequester: FocusRequester,
    onQueryChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit
) {
    val backDescription = stringResourceCompat(R.string.cd_back)
    val clearDescription = stringResourceCompat(R.string.cd_clear_search)
    val colors = MaterialTheme.colorScheme
    val searchShape = RoundedCornerShape(16.dp)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(searchShape)
                .background(colors.surfaceContainerHigh, searchShape),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .semantics {
                        contentDescription = backDescription
                        role = Role.Button
                    }
            ) {
                Icon(
                    painter = painterResource(R.drawable.icon_back),
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize(),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChanged,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .semantics { contentDescription = placeholder },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                )
            }
            if (query.isNotEmpty()) {
                IconButton(
                    onClick = onClear,
                    modifier = Modifier
                        .size(48.dp)
                        .semantics {
                            contentDescription = clearDescription
                            role = Role.Button
                        }
                ) {
                    Icon(
                        painter = painterResource(R.drawable.icon_close),
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchPhaseContent(
    phase: SearchPhase,
    isPrivateMode: Boolean,
    uiState: SearchUiState,
    isActionInProgress: Boolean,
    onRetry: () -> Unit,
    onUserClick: (SearchUser) -> Unit,
    onRecentUserLongClick: (SearchUser) -> Unit,
    onFederatedUserClick: (FederatedUserProfile) -> Unit,
    getAvatarUrl: suspend (String) -> String?
) {
    uiState.federatedState?.let { state ->
        when (state) {
            FederatedSearchState.Loading -> LoadingState()
            is FederatedSearchState.Found -> FederatedSearchResult(
                user = state.user,
                enabled = !isActionInProgress,
                onClick = { onFederatedUserClick(state.user) },
            )
            FederatedSearchState.NotFound -> SearchMessageState(
                icon = R.drawable.icon_search,
                title = stringResourceCompat(R.string.search_federated_not_found_title),
                description = stringResourceCompat(R.string.search_federated_not_found_description),
            )
            FederatedSearchState.TemporarilyUnavailable -> SearchErrorState(onRetry)
            FederatedSearchState.Incompatible -> SearchMessageState(
                icon = R.drawable.icon_info,
                title = stringResourceCompat(R.string.search_federated_incompatible_title),
                description = stringResourceCompat(R.string.search_federated_incompatible_description),
            )
        }
        return
    }

    when (phase) {
        SearchPhase.Idle -> if (!isPrivateMode && uiState.recentProfiles.isNotEmpty()) {
            RecentProfilesRow(
                profiles = uiState.recentProfiles,
                onClick = onUserClick,
                onLongClick = onRecentUserLongClick,
                getAvatarUrl = getAvatarUrl,
            )
        } else {
            SearchMessageState(
                icon = R.drawable.icon_search,
                title = if (isPrivateMode) {
                    stringResourceCompat(R.string.search_private_title)
                } else {
                    stringResourceCompat(R.string.search_users_prompt_title)
                },
                description = if (isPrivateMode) {
                    stringResourceCompat(R.string.search_private_description)
                } else {
                    stringResourceCompat(R.string.search_users_hint_long)
                }
            )
        }

        SearchPhase.TooShort -> SearchMessageState(
            icon = R.drawable.icon_search,
            title = stringResourceCompat(R.string.search_users_title),
            description = stringResourceCompat(R.string.search_too_short)
        )

        SearchPhase.Loading -> LoadingState()

        SearchPhase.Results -> SearchResults(
            users = uiState.users,
            isActionInProgress = isActionInProgress,
            onUserClick = onUserClick,
            getAvatarUrl = getAvatarUrl
        )

        SearchPhase.Empty -> SearchMessageState(
            icon = R.drawable.icon_search,
            title = stringResourceCompat(R.string.search_nothing_found),
            description = stringResourceCompat(R.string.search_try_different)
        )

        SearchPhase.Error -> SearchErrorState(onRetry = onRetry)
    }
}

@Composable
private fun FederatedSearchResult(
    user: FederatedUserProfile,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val name = user.displayName
    SearchGroupedItem(index = 0, count = 1, onClick = onClick, enabled = enabled) {
        ListItem(
            headlineContent = {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = {
                Text(
                    text = "@${user.username}:${user.serverName}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            leadingContent = {
                Surface(
                    modifier = Modifier.size(48.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(name.trim().firstOrNull()?.uppercase() ?: "?", color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

@Composable
private fun SearchResults(
    users: List<SearchUser>,
    isActionInProgress: Boolean,
    onUserClick: (SearchUser) -> Unit,
    getAvatarUrl: suspend (String) -> String?
) {
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        itemsIndexed(
            items = users,
            key = { _, user -> user.userData.userId }
        ) { index, user ->
            SearchUserResult(
                user = user,
                index = index,
                count = users.size,
                enabled = !isActionInProgress,
                onClick = { onUserClick(user) },
                getAvatarUrl = getAvatarUrl,
                modifier = Modifier.animateItem(),
            )
        }
    }
}

@Composable
internal fun SearchUserResult(
    user: SearchUser,
    index: Int,
    count: Int,
    enabled: Boolean,
    onClick: () -> Unit,
    getAvatarUrl: suspend (String) -> String?,
    modifier: Modifier = Modifier,
) {
    val restricted = user.userData.accountStatus != AccountStatus.ACTIVE
    val displayName = when (user.userData.accountStatus) {
        AccountStatus.BLOCKED, AccountStatus.UNKNOWN -> stringResourceCompat(R.string.account_blocked_user)
        AccountStatus.PENDING_DELETION, AccountStatus.DELETED -> stringResourceCompat(R.string.account_deleted_user)
        AccountStatus.ACTIVE -> user.displayFullName
    }
    val displayUsername = if (restricted) "" else user.displayUsername
    val displayAvatar = if (restricted) null else user.displayAvatarFileId
    val accessibilityText = listOf(displayName, displayUsername)
        .filter { it.isNotBlank() }
        .joinToString(", ")
    SearchGroupedItem(
        index = index,
        count = count,
        enabled = enabled,
        onClick = onClick,
        modifier = modifier.semantics { contentDescription = accessibilityText },
    ) {
        ListItem(
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (!restricted) {
                        PrimaryBadgeIcon(
                            userId = user.userData.userId,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                }
            },
            supportingContent = if (displayUsername.isBlank()) null else {
                {
                    Text(
                        text = displayUsername,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            leadingContent = {
                SearchAvatar(
                    fileId = displayAvatar,
                    displayName = displayName,
                    userId = user.userData.userId,
                    getAvatarUrl = getAvatarUrl
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
        )
    }
}

/** Фон экранов поиска совпадает с фоном списка чатов, откуда они открываются. */
@Composable
internal fun searchBackgroundColor(): Color = colorResource(R.color.profile_settings_background)

/** Плавная смена состояний поиска: подсказка, загрузка, результаты, ошибка. */
@Composable
internal fun SearchPhaseTransition(phase: SearchPhase, content: @Composable (SearchPhase) -> Unit) {
    AnimatedContent(
        targetState = phase,
        transitionSpec = { fadeIn(tween(220, delayMillis = 60)) togetherWith fadeOut(tween(120)) },
        modifier = Modifier.fillMaxSize(),
        label = "searchPhase"
    ) { target -> content(target) }
}

/**
 * Строка результата как часть общего блока: у крайних строк большие скругления, у соседних —
 * малые, как в списке непрочитанных чатов.
 */
@Composable
internal fun SearchGroupedItem(
    index: Int,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val outer = 24.dp
    val inner = 6.dp
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 720.dp),
        shape = RoundedCornerShape(
            topStart = if (index == 0) outer else inner,
            topEnd = if (index == 0) outer else inner,
            bottomStart = if (index == count - 1) outer else inner,
            bottomEnd = if (index == count - 1) outer else inner
        ),
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        content = content
    )
}

/** Вкладки поиска: выбранная выделена фоном primaryContainer, как папки в списке чатов; touch target 48dp. */
@Composable
internal fun SearchTabs(selected: SearchTab, labels: List<String>, onSelect: (SearchTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SearchTab.entries.forEachIndexed { index, tab ->
            val isSelected = tab == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (isSelected) colors.primaryContainer else Color.Transparent)
                    .selectable(selected = isSelected, role = Role.Tab, onClick = { onSelect(tab) }),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = labels[index],
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    color = if (isSelected) colors.onPrimaryContainer else colors.onSurfaceVariant
                )
            }
        }
    }
}

/** Индикатор загрузки M3 Expressive с морфингом фигур (View-компонент Material 1.13). */
@Composable
internal fun MorphLoadingIndicator(
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    description: String? = null
) {
    val color = MaterialTheme.colorScheme.primary.toArgb()
    val sizePx = with(LocalDensity.current) { size.roundToPx() }
    AndroidView(
        factory = { context -> LoadingIndicator(context) },
        modifier = modifier.size(size),
        update = { indicator ->
            indicator.setIndicatorColor(color)
            indicator.containerWidth = sizePx
            indicator.containerHeight = sizePx
            indicator.indicatorSize = sizePx * 4 / 5
            indicator.contentDescription = description
        }
    )
}

@Composable
internal fun SearchAvatar(
    fileId: String?,
    displayName: String,
    userId: Long,
    getAvatarUrl: suspend (String) -> String?
) {
    AndroidView(
        factory = { context -> AvatarView(context) },
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .semantics { contentDescription = displayName },
        update = { avatarView ->
            avatarView.loadAvatarByFileId(
                fileId = fileId,
                displayName = displayName,
                userId = userId,
                size = 96,
                getUrlCallback = {
                    if (fileId == null || fileId.isAvatarUrl()) null else getAvatarUrl(fileId)
                }
            )
        }
    )
}

@Composable
internal fun RecentProfilesRow(
    profiles: List<SearchUser>,
    onClick: (SearchUser) -> Unit,
    onLongClick: (SearchUser) -> Unit,
    getAvatarUrl: suspend (String) -> String?,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResourceCompat(R.string.search_recent_profiles_title),
            modifier = Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        LazyRow(
            modifier = Modifier.padding(top = 12.dp),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(profiles, key = { it.userData.userId }) { user ->
                val restricted = user.userData.accountStatus != AccountStatus.ACTIVE
                val displayName = when (user.userData.accountStatus) {
                    AccountStatus.BLOCKED, AccountStatus.UNKNOWN -> stringResourceCompat(R.string.account_blocked_user)
                    AccountStatus.PENDING_DELETION, AccountStatus.DELETED -> stringResourceCompat(R.string.account_deleted_user)
                    AccountStatus.ACTIVE -> user.displayFullName
                }
                Column(
                    modifier = Modifier
                        .width(80.dp)
                        .combinedClickable(
                            onClick = { onClick(user) },
                            onLongClickLabel = stringResourceCompat(R.string.search_recent_profiles_remove),
                            onLongClick = { onLongClick(user) },
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SearchAvatar(
                        fileId = if (restricted) null else user.displayAvatarFileId,
                        displayName = displayName,
                        userId = user.userData.userId,
                        getAvatarUrl = getAvatarUrl,
                    )
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SearchMessageState(
    icon: Int,
    title: String,
    description: String
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Surface(
                modifier = Modifier.size(80.dp),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(icon),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun LoadingState() {
    val loadingDescription = stringResourceCompat(R.string.search_loading)
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            MorphLoadingIndicator(size = 56.dp, description = loadingDescription)
            Text(
                text = stringResourceCompat(R.string.search_loading),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}

@Composable
internal fun SearchErrorState(onRetry: () -> Unit) {
    val title = stringResourceCompat(R.string.search_error_title)
    val description = stringResourceCompat(R.string.search_error_description)
    val retryLabel = stringResourceCompat(R.string.search_retry)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Surface(
                modifier = Modifier.size(80.dp),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.icon_info),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Button(
                onClick = onRetry,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .semantics {
                        contentDescription = retryLabel
                        role = Role.Button
                    },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors()
            ) {
                Text(text = retryLabel, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun BarkFluffSearchTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val darkTheme = androidx.compose.foundation.isSystemInDarkTheme()
    val colorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (darkTheme) {
            androidx.compose.material3.dynamicDarkColorScheme(context)
        } else {
            androidx.compose.material3.dynamicLightColorScheme(context)
        }
    } else {
        fallbackColorScheme(darkTheme)
    }
    val baseTypography = Typography()
    val typography = baseTypography.copy(
        headlineSmall = baseTypography.headlineSmall.copy(fontWeight = FontWeight.Bold)
    )

    val view = androidx.compose.ui.platform.LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !darkTheme
        controller.isAppearanceLightNavigationBars = !darkTheme
    }

    androidx.compose.material3.MaterialTheme(
        colorScheme = colorScheme,
        typography = typography,
        content = content
    )
}

@Composable
private fun fallbackColorScheme(darkTheme: Boolean) = if (darkTheme) {
    darkColorScheme(
        primary = colorResource(R.color.primary),
        onPrimary = colorResource(R.color.on_primary),
        primaryContainer = colorResource(R.color.primary_container),
        onPrimaryContainer = colorResource(R.color.on_primary_container),
        secondary = colorResource(R.color.secondary),
        onSecondary = colorResource(R.color.on_secondary),
        secondaryContainer = colorResource(R.color.secondary_container),
        onSecondaryContainer = colorResource(R.color.on_secondary_container),
        error = colorResource(R.color.error),
        onError = colorResource(R.color.on_error),
        errorContainer = colorResource(R.color.error_container),
        onErrorContainer = colorResource(R.color.on_error_container),
        background = colorResource(R.color.background),
        onBackground = colorResource(R.color.on_background),
        surface = colorResource(R.color.surface),
        onSurface = colorResource(R.color.on_surface),
        surfaceVariant = colorResource(R.color.surface_container),
        onSurfaceVariant = colorResource(R.color.on_surface_variant),
        outline = colorResource(R.color.outline),
        outlineVariant = colorResource(R.color.outline_variant),
        surfaceContainerLow = colorResource(R.color.surface_container_low),
        surfaceContainerHigh = colorResource(R.color.surface_container_high)
    )
} else {
    lightColorScheme(
        primary = colorResource(R.color.primary),
        onPrimary = colorResource(R.color.on_primary),
        primaryContainer = colorResource(R.color.primary_container),
        onPrimaryContainer = colorResource(R.color.on_primary_container),
        secondary = colorResource(R.color.secondary),
        onSecondary = colorResource(R.color.on_secondary),
        secondaryContainer = colorResource(R.color.secondary_container),
        onSecondaryContainer = colorResource(R.color.on_secondary_container),
        error = colorResource(R.color.error),
        onError = colorResource(R.color.on_error),
        errorContainer = colorResource(R.color.error_container),
        onErrorContainer = colorResource(R.color.on_error_container),
        background = colorResource(R.color.background),
        onBackground = colorResource(R.color.on_background),
        surface = colorResource(R.color.surface),
        onSurface = colorResource(R.color.on_surface),
        surfaceVariant = colorResource(R.color.surface_container),
        onSurfaceVariant = colorResource(R.color.on_surface_variant),
        outline = colorResource(R.color.outline),
        outlineVariant = colorResource(R.color.outline_variant),
        surfaceContainerLow = colorResource(R.color.surface_container_low),
        surfaceContainerHigh = colorResource(R.color.surface_container_high)
    )
}

/** Keeps Compose UI files free of Android View context plumbing in previews and tests. */
@Composable
private fun stringResourceCompat(id: Int): String =
    androidx.compose.ui.res.stringResource(id)
