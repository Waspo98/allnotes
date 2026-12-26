package app.overbay.allnotes.ui.editor.toolbar

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.overbay.allnotes.model.DocumentBlock
import app.overbay.allnotes.model.RichSpanKind
import app.overbay.allnotes.ui.editor.spans.RichSpanEngine
import app.overbay.allnotes.ui.theme.AllNotesIcons
import app.overbay.allnotes.ui.theme.AllNotesMotion
import app.overbay.allnotes.ui.workspace.ActiveDialog
import app.overbay.allnotes.ui.workspace.SlashCommandKind
import app.overbay.allnotes.ui.workspace.WorkspaceAction

private data class SpanButtonSpec(
    val icon: ImageVector,
    val label: String,
    val shortcut: String?,
    val kind: RichSpanKind
)

private val InlineSpanSpecs = listOf(
    SpanButtonSpec(AllNotesIcons.FormatBold, "Bold", "Ctrl+B", RichSpanKind.BOLD),
    SpanButtonSpec(AllNotesIcons.FormatItalic, "Italic", "Ctrl+I", RichSpanKind.ITALIC),
    SpanButtonSpec(AllNotesIcons.FormatUnderlined, "Underline", "Ctrl+U", RichSpanKind.UNDERLINE),
    SpanButtonSpec(AllNotesIcons.FormatStrikethrough, "Strikethrough", "Ctrl+Shift+S", RichSpanKind.STRIKETHROUGH),
    SpanButtonSpec(AllNotesIcons.Highlight, "Highlight", null, RichSpanKind.HIGHLIGHT),
    SpanButtonSpec(AllNotesIcons.Code, "Inline Code", null, RichSpanKind.INLINE_CODE)
)

internal val ConvertibleBlockTargets = listOf(
    SlashCommandKind.PARAGRAPH to AllNotesIcons.Paragraph,
    SlashCommandKind.HEADING_1 to AllNotesIcons.Heading,
    SlashCommandKind.HEADING_2 to AllNotesIcons.Heading,
    SlashCommandKind.HEADING_3 to AllNotesIcons.Heading,
    SlashCommandKind.BULLET_LIST to AllNotesIcons.BulletList,
    SlashCommandKind.NUMBERED_LIST to AllNotesIcons.NumberedList,
    SlashCommandKind.CHECKLIST to AllNotesIcons.Checklist,
    SlashCommandKind.CALLOUT to AllNotesIcons.Callout,
    SlashCommandKind.CODE to AllNotesIcons.Code
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudioTooltip(
    label: String,
    enabled: Boolean = true,
    position: TooltipAnchorPosition = TooltipAnchorPosition.Below,
    content: @Composable () -> Unit
) {
    if (!enabled) {
        content()
        return
    }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
            positioning = position,
            spacingBetweenTooltipAndAnchor = 6.dp
        ),
        tooltip = {
            PlainTooltip {
                Text(label, style = MaterialTheme.typography.labelSmall)
            }
        },
        state = rememberTooltipState(),
        content = content
    )
}

@Composable
internal fun ToolbarToggleIcon(
    icon: ImageVector,
    contentDescription: String,
    selected: Boolean,
    showTooltip: Boolean = false,
    buttonSize: Dp = 40.dp,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val bgState = animateColorAsState(
        targetValue = if (selected && enabled) colorScheme.secondaryContainer else Color.Transparent,
        animationSpec = AllNotesMotion.effectsFast(),
        label = "ToolbarToggleBg"
    )
    val baseTint = if (selected && enabled) colorScheme.onSecondaryContainer else colorScheme.onSurfaceVariant
    val iconTint = if (enabled) baseTint else baseTint.copy(alpha = 0.38f)

    StudioTooltip(label = contentDescription, enabled = showTooltip) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier
                .size(buttonSize)
                .focusProperties { canFocus = false }
                .clip(MaterialTheme.shapes.extraSmall)
                .drawBehind {
                    val r = 8.dp.toPx()
                    drawRoundRect(
                        color = bgState.value,
                        cornerRadius = CornerRadius(r, r)
                    )
                }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = iconTint,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
internal fun ParagraphInlineFormatButtons(
    activeParagraph: DocumentBlock.Paragraph?,
    selectionStart: Int,
    selectionEnd: Int,
    showShortcuts: Boolean,
    buttonSize: Dp = 40.dp,
    onOpenFontColorMenu: (() -> Unit)? = null,
    onAction: (WorkspaceAction) -> Unit
) {
    InlineSpanSpecs.forEach { spec ->
        val description = if (showShortcuts && spec.shortcut != null) {
            "${spec.label}  ·  ${spec.shortcut}"
        } else {
            spec.label
        }
        ToolbarToggleIcon(
            icon = spec.icon,
            contentDescription = description,
            selected = activeParagraph != null && RichSpanEngine.hasActiveStyle(
                activeParagraph,
                selectionStart,
                selectionEnd,
                spec.kind
            ),
            showTooltip = showShortcuts,
            buttonSize = buttonSize,
            enabled = activeParagraph != null,
            onClick = { onAction(WorkspaceAction.ToggleSelectionSpan(spec.kind)) }
        )
    }
    FontColorPickerButton(
        activeParagraph = activeParagraph,
        selectionStart = selectionStart,
        selectionEnd = selectionEnd,
        showTooltip = showShortcuts,
        buttonSize = buttonSize,
        onOpenCustomMenu = onOpenFontColorMenu,
        onAction = onAction
    )
    ToolbarToggleIcon(
        icon = AllNotesIcons.Link,
        contentDescription = if (showShortcuts) "Insert Link  ·  Ctrl+K" else "Insert Link",
        selected = activeParagraph != null && RichSpanEngine.hasActiveStyle(
            activeParagraph,
            selectionStart,
            selectionEnd,
            RichSpanKind.LINK
        ),
        showTooltip = showShortcuts,
        buttonSize = buttonSize,
        enabled = activeParagraph != null,
        onClick = { onAction(WorkspaceAction.OpenDialog(ActiveDialog.INSERT_LINK)) }
    )

    val hasClearableFormatting = activeParagraph != null && activeParagraph.effectiveSpans().isNotEmpty()
    if (hasClearableFormatting) {
        StudioTooltip(label = "Clear formatting", enabled = showShortcuts) {
            IconButton(
                onClick = { onAction(WorkspaceAction.ClearActiveParagraphFormatting) },
                modifier = Modifier
                    .size(buttonSize)
                    .focusProperties { canFocus = false }
            ) {
                Icon(
                    imageVector = AllNotesIcons.ClearFormatting,
                    contentDescription = "Clear formatting",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}

@Composable
internal fun BlockTypeConverterPill(
    activeBlock: DocumentBlock?,
    showTooltip: Boolean = false,
    onOpenCustomMenu: (() -> Unit)? = null,
    onAction: (WorkspaceAction) -> Unit
) {
    val currentLabel = when (activeBlock) {
        is DocumentBlock.Paragraph -> "Body"
        is DocumentBlock.Heading -> "H${activeBlock.level}"
        is DocumentBlock.Checklist -> "Todo"
        is DocumentBlock.BulletList -> if (activeBlock.isNumbered) "1. List" else "Bullets"
        is DocumentBlock.Callout -> "Callout"
        is DocumentBlock.CodeSnippet -> "Code"
        else -> return
    }
    var menuExpanded by remember { mutableStateOf(false) }

    Box {
        StudioTooltip(label = "Format current line or block", enabled = showTooltip) {
            Surface(
                onClick = {
                    if (onOpenCustomMenu != null) onOpenCustomMenu() else menuExpanded = true
                },
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = MaterialTheme.shapes.extraSmall,
                modifier = Modifier.focusProperties { canFocus = false }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.padding(start = 11.dp, end = 7.dp, top = 8.dp, bottom = 8.dp)
                ) {
                    Text(
                        text = currentLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Icon(
                        imageVector = AllNotesIcons.ChevronDown,
                        contentDescription = "Convert block type",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }

        if (onOpenCustomMenu == null) {
            val targets = if (activeBlock is DocumentBlock.Paragraph) {
                ConvertibleBlockTargets.filterNot { (kind, _) -> kind == SlashCommandKind.PARAGRAPH }
            } else {
                ConvertibleBlockTargets
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false }
            ) {
                targets.forEach { (kind, icon) ->
                    DropdownMenuItem(
                        text = { Text(kind.title) },
                        leadingIcon = {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onAction(WorkspaceAction.ConvertActiveBlock(kind))
                        }
                    )
                }
            }
        }
    }
    Spacer(modifier = Modifier.width(2.dp))
}
