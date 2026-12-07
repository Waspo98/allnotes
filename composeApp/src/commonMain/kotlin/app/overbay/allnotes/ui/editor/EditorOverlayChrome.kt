package app.overbay.allnotes.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.NotePage
import app.overbay.allnotes.ui.editor.toolbar.MobileReadingPill
import app.overbay.allnotes.ui.ink.FullScreenDrawingDialog
import app.overbay.allnotes.ui.ink.InkFloatingToolbar
import app.overbay.allnotes.ui.theme.AllNotesIcons
import app.overbay.allnotes.ui.theme.AllNotesMotion
import app.overbay.allnotes.ui.workspace.WorkspaceAction
import app.overbay.allnotes.ui.workspace.WorkspaceUiState
import kotlinx.coroutines.delay

@Composable
internal fun BoxScope.EditorStatusSnackbar(
    state: WorkspaceUiState,
    isCompactMobile: Boolean,
    imeVisible: Boolean,
    onAction: (WorkspaceAction) -> Unit
) {
    AnimatedVisibility(
        visible = state.statusBannerMessage != null,
        enter = fadeIn(AllNotesMotion.effectsFast()) + slideInVertically(AllNotesMotion.spatialFast()) { it / 2 },
        exit = fadeOut(AllNotesMotion.effectsFast()) + slideOutVertically(AllNotesMotion.spatialFast()) { it / 2 },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .imePadding()
            .padding(
                horizontal = 16.dp,
                vertical = if (isCompactMobile && imeVisible) 58.dp else 82.dp
            )
    ) {
        Surface(
            color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shape = MaterialTheme.shapes.medium,
            shadowElevation = 6.dp
        ) {
            Row(
                modifier = Modifier.padding(
                    start = 16.dp,
                    end = if (state.statusBannerAction != null) 8.dp else 16.dp,
                    top = if (state.statusBannerAction != null) 4.dp else 11.dp,
                    bottom = if (state.statusBannerAction != null) 4.dp else 11.dp
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = state.statusBannerMessage.orEmpty(),
                    style = MaterialTheme.typography.labelLarge
                )
                val bannerAction = state.statusBannerAction
                val bannerLabel = state.statusBannerActionLabel
                if (bannerAction != null && !bannerLabel.isNullOrBlank()) {
                    TextButton(
                        onClick = {
                            onAction(bannerAction)
                            onAction(WorkspaceAction.DismissStatusBanner)
                        }
                    ) {
                        Text(
                            text = bannerLabel,
                            color = MaterialTheme.colorScheme.inversePrimary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.MobileEditorChromeOverlay(
    state: WorkspaceUiState,
    readingPillHidden: Boolean,
    onAction: (WorkspaceAction) -> Unit
) {
    val activeBlock = state.activeBlock
    val showBlockActions by produceState(
        initialValue = activeBlock is DocumentBlock.Divider ||
            activeBlock is DocumentBlock.Attachment ||
            activeBlock is DocumentBlock.Drawing,
        key1 = activeBlock?.id
    ) {
        when {
            activeBlock == null -> value = false
            activeBlock is DocumentBlock.Divider ||
                activeBlock is DocumentBlock.Attachment ||
                activeBlock is DocumentBlock.Drawing -> value = true
            else -> {
                value = false
                delay(160L)
                value = true
            }
        }
    }

    val hasContent = (showBlockActions && activeBlock != null) || state.activeSection != null

    AnimatedVisibility(
        visible = hasContent && (!readingPillHidden || showBlockActions),
        enter = fadeIn(AllNotesMotion.effectsFast()) + slideInVertically(AllNotesMotion.spatialFast()) { it },
        exit = fadeOut(AllNotesMotion.effectsFast()) + slideOutVertically(AllNotesMotion.spatialFast()) { it },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = 14.dp, start = 16.dp, end = 16.dp)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.BottomCenter
        ) {
            MobileReadingPill(
                state = state,
                showBlockActions = showBlockActions,
                onAction = onAction,
                modifier = Modifier.widthIn(max = 460.dp)
            )
        }
    }
}

@Composable
internal fun EditorScrollEffects(
    state: WorkspaceUiState,
    renderedPage: NotePage,
    listState: LazyListState,
    onAction: (WorkspaceAction) -> Unit
) {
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
}

@Composable
internal fun BoxScope.EditorInkChromeOverlay(
    state: WorkspaceUiState,
    onAction: (WorkspaceAction) -> Unit
) {
    val page = state.activePage ?: return
    val inkState = state.inkState
    val fullScreenBlock = inkState.fullScreenDrawingBlockId?.let { id ->
        page.blocks.firstOrNull { it.id == id } as? DocumentBlock.Drawing
    }
    if (fullScreenBlock != null) {
        FullScreenDrawingDialog(
            block = fullScreenBlock,
            inkState = inkState,
            canUndo = state.canUndo,
            canRedo = state.canRedo,
            onAction = onAction
        )
    }

    AnimatedVisibility(
        visible = inkState.isInkToolbarVisible && fullScreenBlock == null,
        enter = fadeIn(AllNotesMotion.effectsFast()) + slideInVertically(AllNotesMotion.spatialFast()) { it },
        exit = fadeOut(AllNotesMotion.effectsFast()) + slideOutVertically(AllNotesMotion.spatialFast()) { it },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        InkFloatingToolbar(
            inkState = inkState,
            canUndo = state.canUndo,
            canRedo = state.canRedo,
            showAnnotationControls = inkState.isAnnotationOverlayActive ||
                (inkState.activeDrawingBlockId == null && !inkState.areAnnotationsVisible),
            hasAnnotations = page.annotations.isNotEmpty(),
            onAction = onAction,
            onDone = { onAction(WorkspaceAction.SetInkToolbarVisible(false)) }
        )
    }
}

@Composable
internal fun EmptyPageStudioState(onAction: (WorkspaceAction) -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "A Quiet Desk",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Pick a note from your notebooks, or start a fresh page right away.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(20.dp))
            FilledTonalButton(onClick = { onAction(WorkspaceAction.CreatePageInstant(false)) }) {
                Icon(AllNotesIcons.EditNote, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("New Page")
            }
        }
    }
}
