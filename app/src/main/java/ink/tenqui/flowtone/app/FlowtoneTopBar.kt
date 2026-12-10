package ink.tenqui.flowtone.app

import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import ink.tenqui.flowtone.R
import ink.tenqui.flowtone.ui.components.flowtoneCollapsedTitleScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.pager.PagerState
import ink.tenqui.flowtone.ui.components.FlowtoneTopBarContentHeight
import ink.tenqui.flowtone.ui.components.FlowtoneMotion
import ink.tenqui.flowtone.ui.components.FlowtoneTopBarNavigationTitleShift
import ink.tenqui.flowtone.ui.components.FlowtoneTopBarTitleStartPadding
import ink.tenqui.flowtone.ui.library.PlaylistSelectionTopBarState
import kotlinx.coroutines.delay

@Composable
internal fun FlowtoneTopBar(
    selectedTopLevelPage: TopLevelPage,
    pagerState: PagerState,
    secondaryPage: SecondaryPage?,
    additionalPathSegments: List<String>,
    titlePresentation: SecondaryTopBarPresentation? = null,
    pathRootTitle: String? = null,
    titleVisible: Boolean,
    songSelectionState: PlaylistSelectionTopBarState?,
    hideBackButton: Boolean,
    searchActive: Boolean,
    searchQuery: String,
    searchColors: TopLevelSearchColors,
    searchFocusRequest: Int,
    searchKeyboardDismissRequest: Int,
    onBack: () -> Unit,
    onSearchClick: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onExitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onSearchFocusRequestConsumed: () -> Unit,
    onSearchKeyboardDismissRequestConsumed: () -> Unit,
    onSearchInputFocusChange: (Boolean) -> Unit,
    onSearchImeAction: () -> Unit,
    onFullTitleRequest: (String) -> Unit = {},
    playlistSortProgress: Float = 0f,
    modifier: Modifier = Modifier,
    librarySourceControl: @Composable (Float, Boolean) -> Unit = { _, _ -> },
    libraryCollapseProgress: Float = 0f,
    librarySourceExpanded: Boolean = false,
    librarySourceKey: String = "mine",
    libraryUserScrolling: Boolean = false
) {
    val pathSegments = when (secondaryPage) {
        SecondaryPage.Settings -> listOf(SecondaryPage.Settings.title) + additionalPathSegments
        SecondaryPage.About -> listOf(SecondaryPage.About.title)
        SecondaryPage.Updates -> listOf(SecondaryPage.About.title, SecondaryPage.Updates.title)
        SecondaryPage.LocalLibrary -> listOf(SecondaryPage.LocalLibrary.title)
        SecondaryPage.Playlist -> additionalPathSegments.ifEmpty {
            listOf(SecondaryPage.Playlist.title)
        }
        SecondaryPage.Album -> additionalPathSegments.ifEmpty {
            listOf(SecondaryPage.Album.title)
        }
        SecondaryPage.Artist -> listOf(SecondaryPage.Artist.title) + additionalPathSegments
        SecondaryPage.CredentialSources,
        SecondaryPage.CredentialPlatformLogin,
        SecondaryPage.CredentialLoginExecution,
        SecondaryPage.CredentialAccountDetail,
        SecondaryPage.CredentialSourceEdit -> additionalPathSegments
        SecondaryPage.ExtensionSettings,
        SecondaryPage.ExtensionConfiguration -> additionalPathSegments
        SecondaryPage.ExtensionInstall -> emptyList()
        SecondaryPage.ExtensionNetworkAccess -> additionalPathSegments
        SecondaryPage.ExtensionCredentialGrants,
        SecondaryPage.ExtensionCredentialSourcePicker -> additionalPathSegments
        SecondaryPage.ListeningRecords -> listOf(SecondaryPage.ListeningRecords.title)
        SecondaryPage.OpenSource -> listOf(
            SecondaryPage.About.title,
            SecondaryPage.OpenSource.title
        ) + additionalPathSegments
        null -> emptyList()
    }
    val showBackButton = secondaryPage != null && !hideBackButton
    val backButtonProgress by animateFloatAsState(
        targetValue = if (showBackButton) 1f else 0f,
        animationSpec = tween(280, easing = FlowtonePageEasing),
        label = "SecondaryBackButtonProgress"
    )
    val titleVisibilityAlpha by animateFloatAsState(
        targetValue = if (titleVisible) 1f else 0f,
        animationSpec = tween(160, easing = FlowtonePageEasing),
        label = "TopBarTitleVisibilityAlpha"
    )
    var retainedSelectionState by remember {
        mutableStateOf<PlaylistSelectionTopBarState?>(null)
    }
    LaunchedEffect(songSelectionState) {
        if (songSelectionState != null) {
            retainedSelectionState = songSelectionState
        }
    }
    val selectionProgress by animateFloatAsState(
        targetValue = if (songSelectionState != null) 1f else 0f,
        animationSpec = tween(220, easing = FlowtonePageEasing),
        label = "PlaylistSelectionTopBarProgress"
    )
    val displayedSelectionState = songSelectionState ?: retainedSelectionState
    val density = LocalDensity.current
    val navigationShiftPx = with(density) {
        FlowtoneTopBarNavigationTitleShift.toPx()
    } * backButtonProgress
    val searchAvailable = secondaryPage == null && !searchActive
    val librarySourceVisible = searchAvailable && songSelectionState == null
    val librarySourceVisibilityAlpha by animateFloatAsState(
        targetValue = if (librarySourceVisible) 1f else 0f,
        animationSpec = tween(200, easing = FlowtonePageEasing),
        label = "LibrarySourceVisibilityAlpha"
    )
    val titleEndPadding = if (searchAvailable) 84.dp else 24.dp
    val titleExitDistancePx = with(density) { 12.dp.toPx() }
    val actionButtonMotionDistancePx = with(density) { 16.dp.roundToPx() }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .height(FlowtoneTopBarContentHeight)
            .clipToBounds(),
        contentAlignment = Alignment.CenterStart
    ) {
        AnimatedVisibility(
            visible = showBackButton,
            enter = fadeIn(tween(180, easing = FlowtonePageEasing)) +
                slideInHorizontally(tween(260, easing = FlowtonePageEasing)) { -it * 2 },
            exit = fadeOut(tween(140, easing = FlowtonePageEasing)) +
                slideOutHorizontally(tween(260, easing = FlowtonePageEasing)) { -it * 2 },
            modifier = Modifier
                .offset(x = (-8).dp)
                .graphicsLayer { alpha = 1f - playlistSortProgress }
        ) {
            IconButton(
                onClick = {
                    Log.d("FlowtonePlaylistDebug", "TOPBAR_BACK_CLICKED")
                    onBack()
                },
                modifier = Modifier
                    .padding(start = 12.dp)
                    .size(40.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "\u8fd4\u56de",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(FlowtoneTopBarContentHeight)
                .padding(start = FlowtoneTopBarTitleStartPadding, end = titleEndPadding)
                .clipToBounds()
                .graphicsLayer {
                    alpha = titleVisibilityAlpha * (1f - selectionProgress) *
                        (1f - playlistSortProgress)
                    translationX = -titleExitDistancePx * playlistSortProgress
                    // 进入多选时原标题向下退出，退出多选时向上回到原位。
                    translationY = titleExitDistancePx * selectionProgress
                }
        ) {
            titlePresentation?.let { presentation ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { translationX = navigationShiftPx },
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
                ) {
                    presentation.overline?.let { overline ->
                        Text(
                            text = overline,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    Text(
                        text = presentation.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                }
            } ?: FlowtonePathTitle(
                pagerState = pagerState,
                rootPage = selectedTopLevelPage,
                rootTitleOverride = pathRootTitle,
                segments = pathSegments,
                navigationShiftPx = navigationShiftPx,
                onFullTitleRequest = onFullTitleRequest,
                modifier = Modifier.fillMaxSize()
            )
        }
        if (displayedSelectionState != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = selectionProgress
                    }
            ) {
                Text(
                    text = "已选择 ${displayedSelectionState.selectedCount} 首",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = FlowtoneTopBarTitleStartPadding)
                        .graphicsLayer {
                            translationX = navigationShiftPx
                            // 提示进入时从上方向下，退出时向上离开。
                            translationY = -titleExitDistancePx * (1f - selectionProgress)
                        }
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 12.dp)
                        .graphicsLayer {
                            alpha = selectionProgress
                            // 操作图标进入时向左，退出时向右。
                            translationX = titleExitDistancePx * (1f - selectionProgress)
                        }
                ) {
                    displayedSelectionState.onAddNext?.let { onAddNext -> IconButton(
                        onClick = onAddNext,
                        enabled = !displayedSelectionState.busy,
                        colors = IconButtonDefaults.iconButtonColors(
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(
                                alpha = 0.38f
                            )
                        )
                    ) {
                        Box(modifier = Modifier.size(26.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.MusicNote,
                                contentDescription = "添加到下一首",
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .size(22.dp)
                            )
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .size(14.dp)
                            )
                        }
                    } }
                    IconButton(
                        onClick = displayedSelectionState.onAddToPlaylist,
                        enabled = !displayedSelectionState.busy && displayedSelectionState.canAddToPlaylist,
                        colors = IconButtonDefaults.iconButtonColors(
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(
                                alpha = 0.38f
                            )
                        )
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                            contentDescription = "添加到歌单"
                        )
                    }
                    displayedSelectionState.onDelete?.let { onDelete ->
                        IconButton(
                            onClick = onDelete,
                            enabled = !displayedSelectionState.busy
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = "从歌单中移除",
                                tint = if (displayedSelectionState.busy) {
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                } else {
                                    MaterialTheme.colorScheme.error
                                }
                            )
                        }
                    }
                }
            }
        }
        if (librarySourceVisible || librarySourceVisibilityAlpha > 0f) {
            val libraryDistance = TopLevelPage.Library.index - topLevelHeaderPagePosition(pagerState)
            val libraryAlpha = topLevelHeaderAlpha(libraryDistance)
            val libraryActive = librarySourceVisible && librarySourceVisibilityAlpha > 0f &&
                pagerState.currentPage == TopLevelPage.Library.index && !pagerState.isScrollInProgress
            var frozenProgress by remember { mutableStateOf(0f) }
            var heldProgress by remember { mutableStateOf(false) }
            var scrollHandoff by remember { mutableStateOf<Float?>(null) }
            var sourceAtOpen by remember { mutableStateOf(librarySourceKey) }
            val returnProgress = remember { androidx.compose.animation.core.Animatable(0f) }
            val progress = libraryCollapseProgress.coerceIn(0f, 1f)
            val currentProgress by androidx.compose.runtime.rememberUpdatedState(progress)
            val currentSource by androidx.compose.runtime.rememberUpdatedState(librarySourceKey)
            androidx.compose.runtime.SideEffect {
                if (!librarySourceExpanded) {
                    frozenProgress = if (heldProgress) returnProgress.value else (progress + (scrollHandoff ?: 0f)).coerceIn(0f, 1f)
                }
            }
            LaunchedEffect(librarySourceExpanded, libraryUserScrolling) {
                if (librarySourceExpanded) {
                    sourceAtOpen = currentSource
                    heldProgress = true
                    scrollHandoff = null
                    returnProgress.snapTo(frozenProgress)
                } else if (!librarySourceExpanded && heldProgress) {
                    if (libraryUserScrolling) {
                        scrollHandoff = returnProgress.value - currentProgress
                    } else if (sourceAtOpen != currentSource) {
                        returnProgress.animateTo(currentProgress, tween(400, easing = FlowtoneMotion.Easing))
                    }
                    heldProgress = false
                } else if (!librarySourceExpanded && !libraryUserScrolling && scrollHandoff != null) {
                    returnProgress.snapTo((currentProgress + scrollHandoff!!).coerceIn(0f, 1f))
                    heldProgress = true
                    scrollHandoff = null
                    returnProgress.animateTo(currentProgress, tween(400, easing = FlowtoneMotion.Easing))
                    heldProgress = false
                }
            }
            val effectiveProgress = if (librarySourceExpanded) frozenProgress else if (heldProgress) returnProgress.value
                else (progress + (scrollHandoff ?: 0f)).coerceIn(0f, 1f)
            val expandedStyle = MaterialTheme.typography.headlineLarge
            val collapsedStyle = MaterialTheme.typography.titleLarge
            val titleWidth = rememberTextMeasurer().measure(
                stringResource(R.string.top_level_library_title),
                style = expandedStyle.copy(fontWeight = FontWeight.Medium), maxLines = 1
            ).size.width * flowtoneCollapsedTitleScale(expandedStyle, collapsedStyle)
            BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 20.dp, end = 84.dp)
                .graphicsLayer {
                    alpha = libraryAlpha * librarySourceVisibilityAlpha
                    translationX = libraryDistance * TopLevelHeaderTransitionDistance.toPx()
                }.then(if (libraryActive) Modifier else Modifier.clearAndSetSemantics {}),
                contentAlignment = Alignment.CenterStart) {
                val maxTravel = with(density) { (maxWidth - 68.dp).toPx().coerceAtLeast(0f) }
                val travel = (titleWidth + with(density) { 10.dp.toPx() }).coerceAtMost(maxTravel)
                Box(Modifier.offset { IntOffset((travel * effectiveProgress).toInt(), 0) }) {
                    librarySourceControl(effectiveProgress, libraryActive)
                }
            }
        }
        AnimatedVisibility(
            visible = searchAvailable,
            enter = fadeIn(tween(180, easing = FlowtonePageEasing)) +
                slideInHorizontally(tween(260, easing = FlowtonePageEasing)) {
                    actionButtonMotionDistancePx.coerceAtMost(it)
                },
            exit = fadeOut(tween(140, easing = FlowtonePageEasing)) +
                slideOutHorizontally(tween(260, easing = FlowtonePageEasing)) {
                    actionButtonMotionDistancePx.coerceAtMost(it)
                },
            modifier = Modifier.fillMaxSize()
        ) {
            GlobalSearchTopBarControl(
                progress = 0f,
                active = false,
                query = searchQuery,
                colors = searchColors,
                focusRequest = searchFocusRequest,
                keyboardDismissRequest = searchKeyboardDismissRequest,
                onSearchClick = onSearchClick,
                onQueryChange = onSearchQueryChange,
                onExitSearch = onExitSearch,
                onClearSearch = onClearSearch,
                onFocusRequestConsumed = onSearchFocusRequestConsumed,
                onKeyboardDismissRequestConsumed = onSearchKeyboardDismissRequestConsumed,
                onInputFocusChange = onSearchInputFocusChange,
                onImeAction = onSearchImeAction,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun GlobalSearchTopBarControl(
    progress: Float,
    active: Boolean,
    query: String,
    colors: TopLevelSearchColors,
    focusRequest: Int,
    keyboardDismissRequest: Int,
    onSearchClick: () -> Unit,
    onQueryChange: (String) -> Unit,
    onExitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onFocusRequestConsumed: () -> Unit,
    onKeyboardDismissRequestConsumed: () -> Unit,
    onInputFocusChange: (Boolean) -> Unit,
    onImeAction: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusRequester = remember { FocusRequester() }
    val searchFieldDebugId = remember { System.identityHashCode(Any()).toString(16) }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val noRippleInteractionSource = remember { MutableInteractionSource() }
    DisposableEffect(searchFieldDebugId) {
        Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "TOPBAR_FIELD_COMPOSED id=$searchFieldDebugId active=$active")
        onDispose {
            Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "TOPBAR_FIELD_DISPOSED id=$searchFieldDebugId active=$active")
        }
    }
    val backAlpha = ((progress - 0.18f) / 0.82f).coerceIn(0f, 1f)
    val contentAlpha = ((progress - 0.28f) / 0.72f).coerceIn(0f, 1f)
    val searchContainerColor = if (active) {
        colors.container
    } else {
        colors.container.copy(alpha = 0.42f)
    }
    val searchIconColor = if (active) {
        colors.content
    } else {
        colors.content.copy(alpha = 0.58f)
    }

    LaunchedEffect(focusRequest) {
        if (active && focusRequest > 0) {
            delay(240)
            Log.d(
                MainActivity.SEARCH_FOCUS_DEBUG_TAG,
                "REQUEST_FOCUS source=search_focus_request field=$searchFieldDebugId " +
                    "active=$active request=$focusRequest"
            )
            focusRequester.requestFocus()
            keyboardController?.show()
            onFocusRequestConsumed()
        }
    }

    LaunchedEffect(keyboardDismissRequest) {
        if (active && keyboardDismissRequest > 0) {
            Log.d(
                MainActivity.SEARCH_FOCUS_DEBUG_TAG,
                "CLEAR_FOCUS source=keyboard_dismiss_effect field=$searchFieldDebugId " +
                    "active=$active dismiss=$keyboardDismissRequest"
            )
            keyboardController?.hide()
            focusManager.clearFocus(force = true)
            Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "CLEAR_FOCUS_DONE source=keyboard_dismiss_effect field=$searchFieldDebugId")
            onKeyboardDismissRequestConsumed()
        }
    }

    BoxWithConstraints(modifier = modifier) {
        val fieldMaxWidth = (maxWidth - 76.dp).coerceAtLeast(42.dp)
        val fieldWidth = lerpDp(42.dp, fieldMaxWidth, progress)
        val fieldHeight = lerpDp(42.dp, 52.dp, progress)
        val fieldCorner = lerpDp(17.dp, 26.dp, progress)
        val iconSize = lerpDp(23.dp, 22.dp, progress)
        val searchStartPadding = lerpDp(9.5.dp, 17.dp, progress)

        IconButton(
            onClick = {
                Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "CLEAR_FOCUS source=search_back field=$searchFieldDebugId")
                keyboardController?.hide()
                focusManager.clearFocus(force = true)
                Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "CLEAR_FOCUS_DONE source=search_back field=$searchFieldDebugId")
                onExitSearch()
            },
            enabled = active,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .size(48.dp)
                .graphicsLayer {
                    alpha = backAlpha
                }
                .semantics {
                    contentDescription = "\u9000\u51fa\u641c\u7d22"
                }
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface
            )
        }

        Row(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 20.dp)
                .width(fieldWidth)
                .height(fieldHeight)
                .clip(RoundedCornerShape(fieldCorner))
                .background(searchContainerColor)
                .clickable(
                    enabled = !active,
                    interactionSource = noRippleInteractionSource,
                    indication = null,
                    onClick = onSearchClick
                )
                .semantics {
                    contentDescription = "\u641c\u7d22"
                }
                .padding(start = searchStartPadding, end = if (active) 6.dp else 9.5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = searchIconColor,
                modifier = Modifier.size(iconSize)
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = lerpDp(0.dp, 10.dp, progress))
                    .graphicsLayer {
                        alpha = contentAlpha
                    },
                contentAlignment = Alignment.CenterStart
            ) {
                if (query.isBlank()) {
                    Text(
                        text = "\u641c\u7d22\u6b4c\u66f2\u6216\u827a\u672f\u5bb6",
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 16.sp,
                            lineHeight = 20.sp
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    enabled = active,
                    singleLine = true,
                    textStyle = TextStyle(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 16.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Normal
                    ),
                    cursorBrush = SolidColor(colors.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "CLEAR_FOCUS source=ime_action field=$searchFieldDebugId")
                        keyboardController?.hide()
                        focusManager.clearFocus(force = true)
                        Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "CLEAR_FOCUS_DONE source=ime_action field=$searchFieldDebugId")
                            onImeAction()
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onFocusChanged { state ->
                            Log.d(
                                MainActivity.SEARCH_FOCUS_DEBUG_TAG,
                                "TOPBAR_FIELD_FOCUS id=$searchFieldDebugId focused=${state.isFocused} " +
                                    "hasFocus=${state.hasFocus} active=$active request=$focusRequest " +
                                    "dismiss=$keyboardDismissRequest"
                            )
                            onInputFocusChange(state.isFocused)
                        }
                )
            }
            if (active && query.isNotEmpty()) {
                IconButton(
                    onClick = {
                        onClearSearch()
                        Log.d(MainActivity.SEARCH_FOCUS_DEBUG_TAG, "REQUEST_FOCUS source=clear_search field=$searchFieldDebugId active=$active")
                        focusRequester.requestFocus()
                        keyboardController?.show()
                    },
                    modifier = Modifier
                        .size(40.dp)
                        .graphicsLayer {
                            alpha = contentAlpha
                        }
                        .semantics {
                            contentDescription = "\u6e05\u9664\u641c\u7d22\u5185\u5bb9"
                        }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        tint = colors.content,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }
        }
    }
}

private fun lerpDp(
    start: androidx.compose.ui.unit.Dp,
    stop: androidx.compose.ui.unit.Dp,
    fraction: Float
): androidx.compose.ui.unit.Dp {
    return start + (stop - start) * fraction.coerceIn(0f, 1f)
}
