package app.overbay.allnotes.ui.editor

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.ui.editor.blocks.DocumentBlockView
import app.overbay.allnotes.ui.editor.blocks.LocalEditorStructureRevision
import app.overbay.allnotes.ui.editor.blocks.rememberSyncedFieldHolder
import app.overbay.allnotes.ui.editor.toolbar.BlockInsertBottomSheet
import app.overbay.allnotes.ui.editor.toolbar.DesktopFormattingRibbon
import app.overbay.allnotes.ui.editor.toolbar.MobileAccessoryMenuOverlay
import app.overbay.allnotes.ui.editor.toolbar.MobileKeyboardAccessoryBar
import app.overbay.allnotes.ui.ink.PageAnnotationOverlay
import app.overbay.allnotes.ui.media.rememberPlatformAttachmentPicker
import app.overbay.allnotes.ui.theme.AllNotesMotion
import app.overbay.allnotes.ui.theme.accentColor
import app.overbay.allnotes.ui.theme.ambientWashColor
import app.overbay.allnotes.ui.workspace.MobileAccessoryMenu
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import app.overbay.allnotes.ui.workspace.WorkspaceUiState
import kotlinx.coroutines.delay

@Composable
fun DocumentEditorPane(
    state: WorkspaceUiState,
    isCompactMobile: Boolean,
    onAction: (WorkspaceAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val page = state.activePage
    val density = LocalDensity.current
    val requestMediaPicker = rememberPlatformAttachmentPicker(
        onPicked = { picked ->
            onAction(
                WorkspaceAction.InsertAttachment(
                    fileName = picked.fileName,
                    mimeType = picked.mimeType,
                    sizeBytes = picked.sizeBytes,
                    dataBase64 = picked.dataBase64,
                    afterBlockId = state.activeBlockId
                )
            )
        },
        onError = { msg -> onAction(WorkspaceAction.ShowStatusBanner(msg)) }
    )

    LaunchedEffect(state.statusBannerMessage, state.statusBannerActionLabel) {
        if (state.statusBannerMessage != null) {
            delay(if (state.statusBannerAction != null) 4200L else 2800L)
            onAction(WorkspaceAction.DismissStatusBanner)
        }
    }

    var readingPillHidden by remember(page?.id) { mutableStateOf(false) }
    val readingScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < -10f) {
                    readingPillHidden = true
                } else if (available.y > 10f) {
                    readingPillHidden = false
                }
                return Offset.Zero
            }
        }
    }

    val imeInsets = WindowInsets.ime
    val imeVisible by remember(imeInsets, density) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }
    val navBarBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }

    LaunchedEffect(isCompactMobile, imeVisible, state.activeBlockId) {
        if ((!isCompactMobile || !imeVisible || state.activeBlockId == null) &&
            state.mobileAccessoryMenu != MobileAccessoryMenu.NONE
        ) {
            onAction(WorkspaceAction.SetMobileAccessoryMenu(MobileAccessoryMenu.NONE))
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top +
                                if (isCompactMobile) WindowInsetsSides.Horizontal else WindowInsetsSides.End
                        )
                    )
                    .widthIn(max = if (isCompactMobile) 680.dp else 880.dp)
                    .padding(
                        horizontal = if (isCompactMobile) 0.dp else 28.dp,
                        vertical = if (isCompactMobile) 0.dp else 12.dp
                    )
            ) {
                EditorTopBar(
                    state = state,
                    isCompactMobile = isCompactMobile,
                    onAction = onAction
                )

                if (!isCompactMobile && page != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    DesktopFormattingRibbon(
                        state = state,
                        onRequestMediaPicker = requestMediaPicker,
                        onAction = onAction
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }

                if (page == null) {
                    EmptyPageStudioState(onAction = onAction)
                } else {
                    val sectionAccent = state.activeSection?.accent?.accentColor() ?: MaterialTheme.colorScheme.primary
                    val sectionAmbientWash = if (state.preferences.showSectionGradient) {
                        state.activeSection?.accent?.ambientWashColor() ?: Color.Transparent
                    } else {
                        Color.Transparent
                    }

                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        color = if (isCompactMobile) {
                            MaterialTheme.colorScheme.background
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLowest
                        },
                        shape = if (isCompactMobile) RectangleShape else MaterialTheme.shapes.large,
                        shadowElevation = if (isCompactMobile) 0.dp else 1.dp,
                        border = if (isCompactMobile) {
                            null
                        } else {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                        }
                    ) {
                        AnimatedContent(
                            targetState = page.id,
                            transitionSpec = {
                                fadeIn(AllNotesMotion.effectsFast()) togetherWith fadeOut(AllNotesMotion.effectsFast())
                            },
                            label = "PageFadeThrough"
                        ) { animatedPageId ->
                            val livePage = state.pages.firstOrNull { it.id == animatedPageId }
                            val cachedPageState = remember(animatedPageId) { mutableStateOf(livePage ?: page) }
                            if (livePage != null && livePage != cachedPageState.value) {
                                cachedPageState.value = livePage
                            }
                            val renderedPage = cachedPageState.value
                            val listState = rememberLazyListState()
                            val titleHolder = rememberSyncedFieldHolder("page-title-${renderedPage.id}", renderedPage.title)

                            val targetBlockId = state.focusRequest?.blockId ?: state.activeBlockId
                            val targetBlockIndex = if (targetBlockId != null) {
                                renderedPage.blocks.indexOfFirst { it.id == targetBlockId }
                            } else -1

                            LaunchedEffect(targetBlockId, targetBlockIndex, state.focusRequest?.requestToken) {
                                if (targetBlockIndex < 0) return@LaunchedEffect
                                val listIdx = targetBlockIndex + 1
                                val layoutInfo = listState.layoutInfo
                                val itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.index == listIdx }
                                val viewportBottom = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
                                val isIntersectingViewport = itemInfo != null &&
                                    (itemInfo.offset + itemInfo.size) > layoutInfo.viewportStartOffset &&
                                    itemInfo.offset < viewportBottom
                                if (!isIntersectingViewport) {
                                    listState.animateScrollToItem(listIdx)
                                }
                            }

                            LaunchedEffect(state.pageScrollRequest?.token) {
                                val req = state.pageScrollRequest ?: return@LaunchedEffect
                                val viewportH = (listState.layoutInfo.viewportEndOffset - listState.layoutInfo.viewportStartOffset)
                                    .toFloat().coerceAtLeast(320f)
                                listState.animateScrollBy(req.direction * viewportH * 0.85f)
                                onAction(WorkspaceAction.ConsumePageScrollRequest(req.token))
                            }

                            LaunchedEffect(state.pageScrollDeltaRequest?.token) {
                                val req = state.pageScrollDeltaRequest ?: return@LaunchedEffect
                                listState.scrollBy(req.deltaPx)
                                onAction(WorkspaceAction.ConsumePageScrollDeltaRequest(req.token))
                            }

                            val isBlankPage = isBlankPageBody(renderedPage.blocks)
                            val annotating = state.inkState.isAnnotationOverlayActive
                            Box(modifier = Modifier.fillMaxSize()) {
                                CompositionLocalProvider(LocalEditorStructureRevision provides state.structureRevision) {
                                    LazyColumn(
                                        state = listState,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .nestedScroll(readingScrollConnection)
                                            .drawBehind {
                                                if (sectionAmbientWash.alpha > 0f) {
                                                    val washHeight = 112.dp.toPx().coerceAtMost(size.height)
                                                    drawRect(
                                                        brush = Brush.verticalGradient(
                                                            colors = listOf(sectionAmbientWash, Color.Transparent),
                                                            startY = 0f,
                                                            endY = washHeight
                                                        ),
                                                        size = Size(size.width, washHeight)
                                                    )
                                                }
                                            }
                                            .then(
                                                if (isCompactMobile) Modifier else Modifier.navigationBarsPadding().imePadding()
                                            )
                                            .then(
                                                if (annotating) Modifier else Modifier.tapBlankCanvasToFocus(
                                                    listState = listState,
                                                    pageId = renderedPage.id,
                                                    blocks = renderedPage.blocks,
                                                    onFocusTrailingBody = {
                                                        onAction(WorkspaceAction.FocusOrAppendTrailingParagraph)
                                                    }
                                                )
                                            ),
                                        contentPadding = PaddingValues(
                                            start = if (isCompactMobile) 22.dp else 52.dp,
                                            end = if (isCompactMobile) 22.dp else 52.dp,
                                            top = if (isCompactMobile) 4.dp else 36.dp,
                                            bottom = when {
                                                isCompactMobile && imeVisible -> 20.dp
                                                isCompactMobile -> navBarBottomDp + 88.dp
                                                else -> 104.dp
                                            }
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(if (isCompactMobile) 10.dp else 12.dp)
                                    ) {
                                        item(key = pageHeaderItemKey(renderedPage.id), contentType = "page-header") {
                                            DocumentPageHeader(
                                                titleHolder = titleHolder,
                                                updatedAtEpochMs = renderedPage.updatedAtEpochMs,
                                                wordCount = state.wordCount,
                                                readingTimeMinutes = state.readingTimeMinutes,
                                                accentColor = sectionAccent,
                                                isCompactMobile = isCompactMobile,
                                                titleFocusToken = state.titleFocusRequestToken,
                                                onTitleFocusConsumed = { tok -> onAction(WorkspaceAction.ConsumeTitleFocusRequest(tok)) },
                                                onTitleChange = { onAction(WorkspaceAction.UpdateActivePageTitle(it)) },
                                                onTitleEnter = { onAction(WorkspaceAction.FocusOrAppendTrailingParagraph) }
                                            )
                                        }

                                        items(
                                            items = renderedPage.blocks,
                                            key = { it.id },
                                            contentType = { it::class.simpleName }
                                        ) { block ->
                                            val isBlockActive = block.id == state.activeBlockId
                                            val blockFocusRequest = state.focusRequest?.takeIf { it.blockId == block.id }
                                            DocumentBlockView(
                                                block = block,
                                                isActive = isBlockActive,
                                                isCompactMobile = isCompactMobile,
                                                activeCursorOffset = if (isBlockActive) state.selectionEnd else 0,
                                                searchQuery = state.searchQuery,
                                                focusRequest = blockFocusRequest,
                                                onRequestMediaPicker = requestMediaPicker,
                                                onAction = onAction,
                                                showUnfocusedPlaceholder = isBlankPage,
                                                inkState = state.inkState,
                                                modifier = Modifier.animateItem(
                                                    fadeInSpec = AllNotesMotion.effectsFast(),
                                                    fadeOutSpec = AllNotesMotion.effectsFast(),
                                                    placementSpec = AllNotesMotion.spatialFast()
                                                )
                                            )
                                        }

                                        item(key = trailingCanvasItemKey(renderedPage.id), contentType = "trailing-canvas") {
                                            Spacer(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(if (isCompactMobile) 72.dp else 140.dp)
                                            )
                                        }
                                    }
                                }

                                PageAnnotationOverlay(
                                    page = renderedPage,
                                    listState = listState,
                                    inkState = state.inkState,
                                    onAction = onAction,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }
                }

                if (isCompactMobile && page != null && imeVisible) {
                    MobileKeyboardAccessoryBar(
                        state = state,
                        onRequestMediaPicker = requestMediaPicker,
                        onAction = onAction,
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                    )
                }
            }

            if (isCompactMobile && page != null && imeVisible && state.activeBlock != null) {
                MobileAccessoryMenuOverlay(
                    state = state,
                    onAction = onAction
                )
            }

            EditorStatusSnackbar(
                state = state,
                isCompactMobile = isCompactMobile,
                imeVisible = imeVisible,
                onAction = onAction
            )

            if (!isCompactMobile && state.activeSection != null && !state.inkState.isInkToolbarVisible) {
                DesktopBottomPageBar(
                    state = state,
                    onAction = onAction,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .imePadding()
                        .widthIn(max = 760.dp)
                        .padding(horizontal = 28.dp, vertical = 14.dp)
                )
            }

            if (isCompactMobile && page != null && !imeVisible && !state.inkState.isInkToolbarVisible) {
                MobileEditorChromeOverlay(
                    state = state,
                    readingPillHidden = readingPillHidden,
                    onAction = onAction
                )
            }

            EditorInkChromeOverlay(
                state = state,
                onAction = onAction
            )

            if (state.isBlockInsertSheetOpen && page != null) {
                BlockInsertBottomSheet(
                    afterBlockId = state.activeBlockId,
                    showParagraphOption = state.activeBlock !is DocumentBlock.Paragraph,
                    onRequestMediaPicker = requestMediaPicker,
                    onAction = onAction,
                    onDismiss = { onAction(WorkspaceAction.SetBlockInsertSheetOpen(false)) }
                )
            }
        }
    }
}
