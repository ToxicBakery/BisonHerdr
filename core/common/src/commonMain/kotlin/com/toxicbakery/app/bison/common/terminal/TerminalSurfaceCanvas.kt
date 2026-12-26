package com.toxicbakery.app.bison.common.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.toxicbakery.app.bison.common.platform.KeepFocusOnMousePress
import com.toxicbakery.app.bison.common.platform.TerminalInputMethod
import com.toxicbakery.app.bison.common.theme.BisonThemePalette
import com.toxicbakery.app.bison.common.theme.LocalBisonPalette
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.CursorShape
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplit
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplitDirection
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware-Accelerated Compose Terminal Renderer ("Zen Canvas"). The app sets no frame rate: Compose draws a new frame
 * when the cells change.
 *
 * Renders [PaneSurfaceFrame] in the canvas area. [fitTerminalGrid] gives the position of the frame grid: all cells
 * have one scale, and the font size of the glyphs is not below [MIN_TERMINAL_FONT_SP]. When the grid does not fit,
 * the canvas shows the part of the grid that contains the cursor row. The canvas clips its content to its bounds,
 * and it draws no frame content when it is smaller than one cell.
 *
 * The canvas has:
 * - TrueColor (`0x02_RR_GG_BB`), 256-color (`0x01_00_00_XX`), and 16-ANSI color resolution
 * - Bold, italic, dim, reverse, underline, curly underline, strikethrough, and predictive echo
 * - Block, Underline, and Bar cursors
 * - Crisp `2.dp` accent border on the focused pane and per-pane scrollbars
 * - Interactive `24.dp` BSP split handles (`PaneSurfaceFrame.splits`) with magnetic snapping
 *   (25% / 33% / 50% / 67% / 75%), live preview line, and double-tap 50% equalize
 * - Touch gestures: tap to focus, double-tap to toggle single-pane zoom, two-finger pinch font size,
 *   vertical inertial scrollback, and long-press text selection. See [detectTerminalSelection].
 * - Mouse and touchpad: a drag selects text, and the wheel or a two-finger swipe scrolls the pane below the pointer.
 * - Copy and paste with [TerminalSelectionToolbar] and with the keys of [terminalClipboardShortcut].
 *
 * The caller holds the text selection. The canvas draws [selection] and reports each change with
 * [onSelectionChanged]. Thus the caller can remove the selection, for example on system Back. During a selection, the
 * caller must keep [surfaceFrame] the same. See [rememberSelectionFrame].
 *
 * [onPasteText] gets the text of a paste. Its pane ID is null when the paste is for the pane with the focus.
 *
 * With [holdsKeyboardFocus], the terminal gets the keyboard focus when it opens, and takes it back when a different
 * control gets it. The caller sets it while the device has a hardware keyboard. If not, the keys of that keyboard go
 * to the buttons around the terminal. Without a hardware keyboard, the focus also opens the software keyboard. Thus the
 * terminal then gets the focus only from a tap on the canvas or from [keyboardTriggerCount].
 */
@Composable
fun TerminalSurfaceCanvas(
    surfaceFrame: PaneSurfaceFrame?,
    fontSizeSp: Float,
    predictiveEchoUnderlines: Boolean = true,
    keyboardTriggerCount: Int = 0,
    holdsKeyboardFocus: Boolean = false,
    selection: TerminalSelectionRange? = null,
    onPaneFocus: (paneId: String) -> Unit = {},
    onPaneZoomToggle: (paneId: String) -> Unit = {},
    onSplitRatioChanged: (path: List<Boolean>, ratio: Float) -> Unit = { _, _ -> },
    onFontSizeChange: (newFontSizeSp: Float) -> Unit = {},
    onSurfaceResize: (cols: UShort, rows: UShort, cellWidthPx: Int, cellHeightPx: Int) -> Unit = { _, _, _, _ -> },
    onPaneScroll: (paneId: String, offsetFromBottom: Int) -> Unit = { _, _ -> },
    onSelectionChanged: (TerminalSelectionRange?) -> Unit = {},
    onPasteText: (text: String, paneId: String?) -> Unit = { _, _ -> },
    onTextInput: (text: String) -> Unit = {},
    onSpecialKey: (keyCode: ClientKeyCode) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = LocalBisonPalette.current
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 2048)
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val imeState = rememberTextFieldState(initialText = " ", initialSelection = TextRange(1))

    var liveFontSizeSp by remember { mutableFloatStateOf(coerceTerminalFontSizeSp(fontSizeSp)) }
    var lastDispatchedFontSizeSp by remember { mutableFloatStateOf(coerceTerminalFontSizeSp(fontSizeSp)) }
    var zoomIndicatorPulse by remember { mutableIntStateOf(0) }
    var showZoomIndicator by remember { mutableStateOf(false) }

    LaunchedEffect(fontSizeSp) {
        if (abs(fontSizeSp - lastDispatchedFontSizeSp) > 0.35f) {
            liveFontSizeSp = coerceTerminalFontSizeSp(fontSizeSp)
            lastDispatchedFontSizeSp = liveFontSizeSp
        }
    }

    LaunchedEffect(zoomIndicatorPulse) {
        if (zoomIndicatorPulse > 0) {
            showZoomIndicator = true
            delay(1_400L)
            showZoomIndicator = false
        }
    }

    LaunchedEffect(keyboardTriggerCount) {
        if (keyboardTriggerCount > 0) {
            val _ = runCatching { focusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    KeepFocusOnMousePress()

    var hasKeyboardFocus by remember { mutableStateOf(false) }
    LaunchedEffect(holdsKeyboardFocus, hasKeyboardFocus) {
        if (holdsKeyboardFocus && !hasKeyboardFocus) {
            val _ = runCatching { focusRequester.requestFocus() }
        }
    }

    val baseTextStyle = remember(liveFontSizeSp, palette.text) {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = liveFontSizeSp.sp,
            color = palette.text,
            lineHeight = liveFontSizeSp.sp,
        )
    }

    val measuredCell = remember(baseTextStyle, density) {
        val result = textMeasurer.measure("M", style = baseTextStyle)
        val w = max(result.size.width, 6)
        val h = max(result.size.height, 10)
        w to h
    }
    val cellWidthPx = measuredCell.first
    val cellHeightPx = measuredCell.second

    var activeDragSplit by remember { mutableStateOf<PaneSurfaceSplit?>(null) }
    var activeDragRatio by remember { mutableFloatStateOf(0.5f) }
    val dragScroll = remember { PaneDragScroll() }
    val dragTarget = remember { PaneDragTarget() }
    var canvasSizePx by remember { mutableStateOf(IntSize.Zero) }
    var isSelecting by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val terminalClipboard = rememberTerminalClipboard(onPaste = onPasteText)

    fun runClipboardAction(action: TerminalClipboardShortcut) {
        when (action) {
            TerminalClipboardShortcut.Copy -> if (selection != null && surfaceFrame != null) {
                terminalClipboard.copy(surfaceFrame.selectedText(selection))
            }

            TerminalClipboardShortcut.Paste -> {
                // The toolbar can be on a pane with no focus. As with a tap, the pane then gets the focus.
                val pane = surfaceFrame?.panes?.firstOrNull { it.paneId == selection?.paneId }
                if (pane != null && !pane.focused) onPaneFocus(pane.paneId)
                terminalClipboard.paste(paneId = pane?.paneId)
            }

            TerminalClipboardShortcut.CloseSelection -> Unit
        }
        onSelectionChanged(null)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            // The clipboard keys. This handler gets a key before the hidden text field does.
            .onPreviewKeyEvent { keyEvent ->
                val action = terminalClipboardShortcut(
                    key = keyEvent.key,
                    isCtrlPressed = keyEvent.isCtrlPressed,
                    isShiftPressed = keyEvent.isShiftPressed,
                    isAltPressed = keyEvent.isAltPressed,
                    hasSelection = selection != null,
                )
                if (action != null && keyEvent.type == KeyEventType.KeyDown) runClipboardAction(action)
                action != null
            }
            .terminalSelectionFocus(hasSelection = selection != null)
            .background(palette.terminalBg)
            .onSizeChanged { canvasSizePx = it }
            .clipToBounds()
            .testTag("terminalSurfaceCanvas")
    ) {
        // A canvas with no width or no height gives no request and an empty fit. The canvas then draws no cell.
        val gridRequest = remember(canvasSizePx, cellWidthPx, cellHeightPx, liveFontSizeSp) {
            terminalGridRequest(
                canvasWidthPx = canvasSizePx.width,
                canvasHeightPx = canvasSizePx.height,
                cellWidthPx = cellWidthPx,
                cellHeightPx = cellHeightPx,
                fontSizeSp = liveFontSizeSp,
            )
        }

        LaunchedEffect(gridRequest, canvasSizePx) {
            if (gridRequest != null) {
                onSurfaceResize(
                    gridRequest.cols.toUShort(),
                    gridRequest.rows.toUShort(),
                    gridRequest.cellWidthPx,
                    gridRequest.cellHeightPx,
                )
            }
        }

        // One fit gives the cell size, the origin, and the visible part of the grid. The draw code, the split
        // handles, and the touch positions all use it.
        val frameData = surfaceFrame?.frame
        val frameCursor = frameData?.cursor?.takeIf { it.visible }
        val gridFit = remember(
            canvasSizePx,
            cellWidthPx,
            cellHeightPx,
            liveFontSizeSp,
            frameData?.width,
            frameData?.height,
            frameCursor?.x,
            frameCursor?.y,
        ) {
            fitTerminalGrid(
                frame = frameData,
                canvasWidthPx = canvasSizePx.width.toFloat(),
                canvasHeightPx = canvasSizePx.height.toFloat(),
                cellWidthPx = cellWidthPx.toFloat(),
                cellHeightPx = cellHeightPx.toFloat(),
                fontSizeSp = liveFontSizeSp,
            )
        }
        val gridCellWidth = gridFit.cellWidthPx
        val gridCellHeight = gridFit.cellHeightPx

        // The glyphs and the cells have the same scale, so the glyphs keep their shape.
        val renderFontSizeSp = liveFontSizeSp * gridFit.scale
        val renderTextStyle = remember(renderFontSizeSp) {
            TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = renderFontSizeSp.sp,
                color = Color.Unspecified,
                lineHeight = renderFontSizeSp.sp,
                textDecoration = TextDecoration.None,
            )
        }
        val normalStyle = remember(renderTextStyle) {
            renderTextStyle.copy(
                color = Color.Unspecified,
                fontWeight = FontWeight.Normal,
                fontStyle = FontStyle.Normal,
                textDecoration = TextDecoration.None,
            )
        }
        val boldStyle = remember(renderTextStyle) {
            renderTextStyle.copy(
                color = Color.Unspecified,
                fontWeight = FontWeight.Bold,
                fontStyle = FontStyle.Normal,
                textDecoration = TextDecoration.None,
            )
        }
        val italicStyle = remember(renderTextStyle) {
            renderTextStyle.copy(
                color = Color.Unspecified,
                fontWeight = FontWeight.Normal,
                fontStyle = FontStyle.Italic,
                textDecoration = TextDecoration.None,
            )
        }
        val boldItalicStyle = remember(renderTextStyle) {
            renderTextStyle.copy(
                color = Color.Unspecified,
                fontWeight = FontWeight.Bold,
                fontStyle = FontStyle.Italic,
                textDecoration = TextDecoration.None,
            )
        }
        val asciiGlyphCache = remember(normalStyle, boldStyle, italicStyle, boldItalicStyle, textMeasurer, density) {
            AsciiGlyphCache.build(
                textMeasurer = textMeasurer,
                normalStyle = normalStyle,
                boldStyle = boldStyle,
                italicStyle = italicStyle,
                boldItalicStyle = boldItalicStyle,
            )
        }
        val scratchPath = remember { Path() }

        val currentSurfaceFrame by rememberUpdatedState(surfaceFrame)
        val currentGridFit by rememberUpdatedState(gridFit)
        val currentOnPaneFocus by rememberUpdatedState(onPaneFocus)
        val currentOnPaneZoomToggle by rememberUpdatedState(onPaneZoomToggle)
        val currentOnFontSizeChange by rememberUpdatedState(onFontSizeChange)
        val currentOnPaneScroll by rememberUpdatedState(onPaneScroll)
        val currentOnSelectionChanged by rememberUpdatedState(onSelectionChanged)
        val currentSelection by rememberUpdatedState(selection)
        val selectionTarget = remember(haptics) {
            object : TerminalSelectionTarget {
                override val frame: PaneSurfaceFrame? get() = currentSurfaceFrame
                override val fit: TerminalGridFit get() = currentGridFit
                override val selection: TerminalSelectionRange? get() = currentSelection

                override fun onSelectionChanged(selection: TerminalSelectionRange) = currentOnSelectionChanged(selection)

                override fun onDraggingChanged(isDragging: Boolean) {
                    isSelecting = isDragging
                }

                override fun onLongPress() = haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
        val currentOnTextInput by rememberUpdatedState { text: String ->
            if (isKeyboardPaste(text)) onPasteText(terminalPasteText(text), null) else onTextInput(text)
        }
        val currentOnSpecialKey by rememberUpdatedState(onSpecialKey)

        // Hidden IME receiver so tapping the terminal or pressing keys types directly into the focused pane
        TerminalInputMethod {
            BasicTextField(
                state = imeState,
                inputTransformation = {
                    val raw = asCharSequence().toString()
                    when {
                        raw.isEmpty() -> {
                            currentOnSpecialKey(ClientKeyCode.Backspace)
                        }
                        raw.startsWith(" ") && raw.length > 1 -> {
                            val delta = raw.substring(1)
                            if (delta == "\n" || delta == "\r") {
                                currentOnSpecialKey(ClientKeyCode.Enter)
                            } else {
                                currentOnTextInput(delta)
                            }
                        }
                        raw != " " -> {
                            if (raw == "\n" || raw == "\r") {
                                currentOnSpecialKey(ClientKeyCode.Enter)
                            } else {
                                currentOnTextInput(raw)
                            }
                        }
                    }
                    replace(0, length, " ")
                    placeCursorAfterCharAt(0)
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Send,
                ),
                onKeyboardAction = {
                    currentOnSpecialKey(ClientKeyCode.Enter)
                },
                modifier = Modifier
                    .size(1.dp)
                    .alpha(0.01f)
                    .focusRequester(focusRequester)
                    .onFocusChanged { hasKeyboardFocus = it.isFocused }
                    .testTag("terminalImeInput")
                    .onPreviewKeyEvent { keyEvent ->
                        if (keyEvent.type == KeyEventType.KeyDown) {
                            when (keyEvent.key) {
                                Key.Enter, Key.NumPadEnter -> {
                                    onSpecialKey(ClientKeyCode.Enter)
                                    true
                                }
                                Key.Backspace -> {
                                    onSpecialKey(ClientKeyCode.Backspace)
                                    true
                                }
                                Key.Delete -> {
                                    onSpecialKey(ClientKeyCode.Delete)
                                    true
                                }
                                Key.Insert -> {
                                    onSpecialKey(ClientKeyCode.Insert)
                                    true
                                }
                                Key.Tab -> {
                                    onSpecialKey(ClientKeyCode.Tab)
                                    true
                                }
                                Key.Escape -> {
                                    onSpecialKey(ClientKeyCode.Escape)
                                    true
                                }
                                Key.DirectionUp -> {
                                    onSpecialKey(ClientKeyCode.Up)
                                    true
                                }
                                Key.DirectionDown -> {
                                    onSpecialKey(ClientKeyCode.Down)
                                    true
                                }
                                Key.DirectionLeft -> {
                                    onSpecialKey(ClientKeyCode.Left)
                                    true
                                }
                                Key.DirectionRight -> {
                                    onSpecialKey(ClientKeyCode.Right)
                                    true
                                }
                                Key.MoveHome -> {
                                    onSpecialKey(ClientKeyCode.Home)
                                    true
                                }
                                Key.MoveEnd -> {
                                    onSpecialKey(ClientKeyCode.End)
                                    true
                                }
                                Key.PageUp -> {
                                    onSpecialKey(ClientKeyCode.PageUp)
                                    true
                                }
                                Key.PageDown -> {
                                    onSpecialKey(ClientKeyCode.PageDown)
                                    true
                                }
                                else -> false
                            }
                        } else {
                            false
                        }
                    },
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { offset ->
                            // During a selection, a tap only closes the selection. The keyboard stays as it is.
                            if (currentSelection != null) {
                                currentOnSelectionChanged(null)
                                return@detectTapGestures
                            }
                            val cell = currentGridFit.nearestCellAt(offset.x, offset.y)
                            val tappedPane = cell?.let { tapped ->
                                currentSurfaceFrame?.panes?.firstOrNull { pane ->
                                    pane.rect.contains(tapped.col, tapped.row)
                                }
                            }
                            if (tappedPane != null && !tappedPane.focused) {
                                currentOnPaneFocus(tappedPane.paneId)
                            }
                            val _ = runCatching { focusRequester.requestFocus() }
                            keyboardController?.show()
                        },
                        onDoubleTap = { offset ->
                            val cell = currentGridFit.nearestCellAt(offset.x, offset.y)
                            val tappedPane = cell?.let { tapped ->
                                currentSurfaceFrame?.panes?.firstOrNull { pane ->
                                    pane.rect.contains(tapped.col, tapped.row)
                                }
                            } ?: currentSurfaceFrame?.panes?.firstOrNull { it.focused }
                            if (tappedPane != null) {
                                currentOnPaneZoomToggle(tappedPane.paneId)
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // A drag with a mouse selects text, and a drag of a selection handle moves the handle.
                        if (down.isConsumed || down.type == PointerType.Mouse) return@awaitEachGesture
                        dragScroll.start()
                        dragTarget.start()
                        var isPinching = false
                        // One drag scrolls one pane. PaneDragTarget keeps the distance from the top of
                        // the history when new lines arrive, and adds each scroll step to it.
                        // A 120 Hz display sends small pan deltas of 1 to 3 px in each frame during a slow drag.
                        // PaneDragScroll adds the movement across frames and starts each gesture with no remainder.
                        do {
                            val event = awaitPointerEvent()
                            // A long press started a selection. The drag now changes the selection.
                            if (!isPinching && event.changes.any { it.isConsumed }) break
                            val pressedCount = event.changes.count { it.pressed }
                            if (pressedCount >= 2) {
                                isPinching = true
                                showZoomIndicator = true
                                val zoomChange = event.calculateZoom()
                                if (abs(zoomChange - 1f) > 0.002f) {
                                    liveFontSizeSp = coerceTerminalFontSizeSp(liveFontSizeSp * zoomChange)
                                }
                                event.changes.forEach { it.consume() }
                            } else if (!isPinching && pressedCount == 1) {
                                val pan = event.calculatePan()
                                val step = dragScroll.onPan(
                                    panX = pan.x,
                                    panY = pan.y,
                                    cellHeightPx = currentGridFit.cellHeightPx,
                                    touchSlopPx = viewConfiguration.touchSlop,
                                )
                                if (step.consume) currentSelection?.let { currentOnSelectionChanged(null) }
                                if (step.lineDelta != 0) {
                                    val centroid = event.calculateCentroid(useCurrent = true)
                                    // With no cell below the finger, the drag scrolls the focused pane.
                                    val cell = currentGridFit.nearestCellAt(centroid.x, centroid.y)
                                    dragTarget.step(
                                        lineDelta = step.lineDelta,
                                        panes = currentSurfaceFrame?.panes.orEmpty(),
                                        col = cell?.col ?: -1,
                                        row = cell?.row ?: -1,
                                    )?.let { request ->
                                        currentOnPaneScroll(request.paneId, request.offsetFromBottom)
                                    }
                                }
                                if (step.consume) {
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        } while (event.changes.any { it.pressed })

                        if (isPinching) {
                            zoomIndicatorPulse++
                            if (abs(liveFontSizeSp - lastDispatchedFontSizeSp) > 0.01f) {
                                lastDispatchedFontSizeSp = liveFontSizeSp
                                currentOnFontSizeChange(liveFontSizeSp)
                            }
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTerminalMouseScroll(
                        cellHeightPx = { currentGridFit.cellHeightPx },
                        onScroll = { position, lineDelta ->
                            currentSelection?.let { currentOnSelectionChanged(null) }
                            val cell = currentGridFit.nearestCellAt(position.x, position.y)
                            dragTarget.step(
                                lineDelta = lineDelta,
                                panes = currentSurfaceFrame?.panes.orEmpty(),
                                col = cell?.col ?: -1,
                                row = cell?.row ?: -1,
                            )?.let { request -> currentOnPaneScroll(request.paneId, request.offsetFromBottom) }
                        },
                        onScrollStart = { dragTarget.start() },
                    )
                }
                // The last pointer input gets each event first. The selection must get it before the tap and the scroll.
                .pointerInput(selectionTarget) { detectTerminalSelection(selectionTarget) }
        ) {
            drawRect(color = palette.terminalBg, size = size)

            // An empty fit has no cell in view: the canvas has no size, or it is smaller than one cell.
            if (surfaceFrame != null && !gridFit.isEmpty) {
                drawInGrid(gridFit) {
                    drawFrameCells(
                        frame = surfaceFrame.frame,
                        gridFit = gridFit,
                        normalStyle = normalStyle,
                        boldStyle = boldStyle,
                        italicStyle = italicStyle,
                        boldItalicStyle = boldItalicStyle,
                        asciiGlyphCache = asciiGlyphCache,
                        scratchPath = scratchPath,
                        textMeasurer = textMeasurer,
                        palette = palette,
                        predictiveEchoUnderlines = predictiveEchoUnderlines,
                    )

                    if (selection != null) {
                        drawSelectionRows(
                            rows = surfaceFrame.selectionRows(selection),
                            cellWidth = gridCellWidth,
                            cellHeight = gridCellHeight,
                            color = palette.accent.copy(alpha = 0.38f),
                        )
                    }

                    surfaceFrame.panes.forEach { pane ->
                        drawPaneChrome(
                            pane = pane,
                            cellWidth = gridCellWidth,
                            cellHeight = gridCellHeight,
                            scale = gridFit.scale,
                            palette = palette,
                        )
                    }

                    surfaceFrame.frame.cursor?.let { cursor ->
                        if (cursor.visible) {
                            drawCursor(
                                col = cursor.x.toInt(),
                                row = cursor.y.toInt(),
                                shape = cursor.shape,
                                cellWidth = gridCellWidth,
                                cellHeight = gridCellHeight,
                                palette = palette,
                            )
                        }
                    }
                }

                surfaceFrame.popup?.let { popup ->
                    // The dim layer covers the full canvas. The popup is in the grid.
                    drawRect(color = Color.Black.copy(alpha = 0.45f), size = size)
                    drawInGrid(gridFit) {
                        drawPopupOverlay(
                            popup = popup,
                            cellWidth = gridCellWidth,
                            cellHeight = gridCellHeight,
                            baseTextStyle = baseTextStyle,
                            textMeasurer = textMeasurer,
                            palette = palette,
                        )
                    }
                }

                val handles = selection?.let { range ->
                    terminalSelectionHandles(
                        range = range,
                        fit = gridFit,
                        canvasWidthPx = size.width,
                        canvasHeightPx = size.height,
                        radiusPx = TerminalSelectionHandleRadius.toPx(),
                    )
                }
                if (handles != null) {
                    drawSelectionHandles(
                        handles = handles,
                        radiusPx = TerminalSelectionHandleRadius.toPx(),
                        color = palette.accent,
                        ringColor = palette.terminalBg,
                    )
                }

                val draggingSplit = activeDragSplit
                if (draggingSplit != null) {
                    drawInGrid(gridFit) {
                        drawSplitDragPreview(
                            split = draggingSplit,
                            ratio = activeDragRatio,
                            cellWidth = gridCellWidth,
                            cellHeight = gridCellHeight,
                            palette = palette,
                        )
                    }
                }
            }
        }

        // Interactive 24.dp BSP Split Handles
        // A canvas that shows no cell has no handle. A handle of a hidden part of the grid is outside the bounds.
        val visibleSplits = if (gridFit.isEmpty) emptyList() else surfaceFrame?.splits.orEmpty()
        visibleSplits.forEach { split ->
            key(split.id) {
                val touchTargetPx = with(density) { 24.dp.toPx() }
                val hitX = gridFit.columnLeftPx(split.hitRect.x.toInt())
                val hitY = gridFit.rowTopPx(split.hitRect.y.toInt())
                val hitW = max(split.hitRect.width.toInt() * gridCellWidth, gridCellWidth)
                val hitH = max(split.hitRect.height.toInt() * gridCellHeight, gridCellHeight)

                val boxLeftPx = if (split.direction == PaneSurfaceSplitDirection.Vertical) {
                    hitX + (hitW / 2f) - (touchTargetPx / 2f)
                } else {
                    hitX
                }
                val boxTopPx = if (split.direction == PaneSurfaceSplitDirection.Horizontal) {
                    hitY + (hitH / 2f) - (touchTargetPx / 2f)
                } else {
                    hitY
                }
                val boxWidthDp = with(density) {
                    if (split.direction == PaneSurfaceSplitDirection.Vertical) 24.dp else hitW.toDp()
                }
                val boxHeightDp = with(density) {
                    if (split.direction == PaneSurfaceSplitDirection.Horizontal) 24.dp else hitH.toDp()
                }

                Box(
                    modifier = Modifier
                        .offset { IntOffset(boxLeftPx.roundToInt(), boxTopPx.roundToInt()) }
                        .size(width = boxWidthDp, height = boxHeightDp)
                        .testTag("splitHandle_${split.id}")
                        .pointerInput(split, gridCellWidth, gridCellHeight) {
                            detectTapGestures(
                                onDoubleTap = {
                                    onSplitRatioChanged(split.path, 0.5f)
                                }
                            )
                        }
                        .pointerInput(split, gridCellWidth, gridCellHeight) {
                            var currentRatio = split.ratio
                            detectDragGestures(
                                onDragStart = {
                                    currentRatio = split.ratio
                                    activeDragSplit = split
                                    activeDragRatio = currentRatio
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val workspaceSpanPx = if (split.direction == PaneSurfaceSplitDirection.Vertical) {
                                        max(1f, split.workspaceRect.width.toInt() * gridCellWidth)
                                    } else {
                                        max(1f, split.workspaceRect.height.toInt() * gridCellHeight)
                                    }
                                    val deltaRatio = if (split.direction == PaneSurfaceSplitDirection.Vertical) {
                                        dragAmount.x / workspaceSpanPx
                                    } else {
                                        dragAmount.y / workspaceSpanPx
                                    }
                                    currentRatio = (currentRatio + deltaRatio).coerceIn(0.10f, 0.90f)
                                    activeDragRatio = snapSplitRatio(currentRatio)
                                },
                                onDragEnd = {
                                    val finalRatio = snapSplitRatio(currentRatio)
                                    activeDragSplit = null
                                    onSplitRatioChanged(split.path, finalRatio)
                                },
                                onDragCancel = {
                                    activeDragSplit = null
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    // Pill grabber visual cue on the divider
                    Box(
                        modifier = Modifier
                            .size(
                                width = if (split.direction == PaneSurfaceSplitDirection.Vertical) 4.dp else 32.dp,
                                height = if (split.direction == PaneSurfaceSplitDirection.Vertical) 32.dp else 4.dp,
                            )
                            .background(
                                color = palette.accent.copy(alpha = 0.55f),
                                shape = RoundedCornerShape(2.dp),
                            )
                    )
                }
            }
        }

        // Live Pinch-to-Zoom text size indicator pill
        if (showZoomIndicator) {
            val zoomPercent = ((liveFontSizeSp / 13f) * 100f).roundToInt()
            val roundedSp = ((liveFontSizeSp * 10f).roundToInt() / 10f)
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp)
                    .testTag("zoomIndicatorPill"),
                shape = RoundedCornerShape(18.dp),
                color = palette.panelBg.copy(alpha = 0.94f),
                tonalElevation = 6.dp,
            ) {
                Row(
                    modifier = Modifier
                        .border(1.dp, palette.accent.copy(alpha = 0.65f), RoundedCornerShape(18.dp))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "A-",
                        style = baseTextStyle.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.accent,
                        ),
                        modifier = Modifier
                            .clickable {
                                val next = coerceTerminalFontSizeSp(liveFontSizeSp - 1.5f)
                                liveFontSizeSp = next
                                lastDispatchedFontSizeSp = next
                                zoomIndicatorPulse++
                                currentOnFontSizeChange(next)
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    val gridSizeText = gridRequest?.let { " · ${it.cols}x${it.rows}" }.orEmpty()
                    Text(
                        text = "${roundedSp}sp ($zoomPercent%$gridSizeText)",
                        style = baseTextStyle.copy(fontSize = 12.sp, color = palette.text),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "A+",
                        style = baseTextStyle.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.accent,
                        ),
                        modifier = Modifier
                            .clickable {
                                val next = coerceTerminalFontSizeSp(liveFontSizeSp + 1.5f)
                                liveFontSizeSp = next
                                lastDispatchedFontSizeSp = next
                                zoomIndicatorPulse++
                                currentOnFontSizeChange(next)
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    if (zoomPercent != 100) {
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "Reset",
                            style = baseTextStyle.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.green,
                            ),
                            modifier = Modifier
                                .clickable {
                                    liveFontSizeSp = 13f
                                    lastDispatchedFontSizeSp = 13f
                                    zoomIndicatorPulse++
                                    currentOnFontSizeChange(13f)
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }

        // The actions of the selection. They hide during a drag, so that they do not cover the text.
        if (selection != null && surfaceFrame != null && !gridFit.isEmpty && !isSelecting) {
            TerminalSelectionToolbar(
                range = selection,
                fit = gridFit,
                canCopy = surfaceFrame.selectedText(selection).isNotEmpty(),
                onCopy = { runClipboardAction(TerminalClipboardShortcut.Copy) },
                onPaste = { runClipboardAction(TerminalClipboardShortcut.Paste) },
                onSelectAll = { surfaceFrame.allTextOf(selection.paneId)?.let(onSelectionChanged) },
                onClose = { runClipboardAction(TerminalClipboardShortcut.CloseSelection) },
            )
        }
    }
}

@Immutable
private class AsciiGlyphCache(
    private val normal: Array<TextLayoutResult>,
    private val bold: Array<TextLayoutResult>,
    private val italic: Array<TextLayoutResult>,
    private val boldItalic: Array<TextLayoutResult>,
) {
    fun lookup(
        code: Int,
        isBold: Boolean,
        isItalic: Boolean,
    ): TextLayoutResult? {
        if (code !in FIRST_ASCII..LAST_ASCII) return null
        val index = code - FIRST_ASCII
        return when {
            isBold && isItalic -> boldItalic[index]
            isBold -> bold[index]
            isItalic -> italic[index]
            else -> normal[index]
        }
    }

    companion object {
        private const val FIRST_ASCII = 0x21
        private const val LAST_ASCII = 0x7E
        private const val COUNT = LAST_ASCII - FIRST_ASCII + 1
        private val ASCII_STRINGS = Array(COUNT) { (FIRST_ASCII + it).toChar().toString() }

        fun build(
            textMeasurer: TextMeasurer,
            normalStyle: TextStyle,
            boldStyle: TextStyle,
            italicStyle: TextStyle,
            boldItalicStyle: TextStyle,
        ): AsciiGlyphCache = AsciiGlyphCache(
            normal = Array(COUNT) { i ->
                textMeasurer.measure(text = ASCII_STRINGS[i], style = normalStyle, softWrap = false, maxLines = 1)
            },
            bold = Array(COUNT) { i ->
                textMeasurer.measure(text = ASCII_STRINGS[i], style = boldStyle, softWrap = false, maxLines = 1)
            },
            italic = Array(COUNT) { i ->
                textMeasurer.measure(text = ASCII_STRINGS[i], style = italicStyle, softWrap = false, maxLines = 1)
            },
            boldItalic = Array(COUNT) { i ->
                textMeasurer.measure(text = ASCII_STRINGS[i], style = boldItalicStyle, softWrap = false, maxLines = 1)
            },
        )
    }
}

/**
 * Runs [block] with the origin at the top left corner of the cell (0, 0) of the grid. The clip is the visible part
 * of the grid, so a cell or a pane border that is out of view does not show in the margin.
 */
private inline fun DrawScope.drawInGrid(gridFit: TerminalGridFit, block: DrawScope.() -> Unit) {
    clipRect(
        left = gridFit.visibleLeftPx,
        top = gridFit.visibleTopPx,
        right = gridFit.visibleLeftPx + gridFit.visibleWidthPx,
        bottom = gridFit.visibleTopPx + gridFit.visibleHeightPx,
    ) {
        translate(left = gridFit.originXPx, top = gridFit.originYPx, block = block)
    }
}

/** Draws the cells of [frame] that [gridFit] has in view. The origin is the top left corner of the cell (0, 0). */
private fun DrawScope.drawFrameCells(
    frame: FrameData,
    gridFit: TerminalGridFit,
    normalStyle: TextStyle,
    boldStyle: TextStyle,
    italicStyle: TextStyle,
    boldItalicStyle: TextStyle,
    asciiGlyphCache: AsciiGlyphCache,
    scratchPath: Path,
    textMeasurer: TextMeasurer,
    palette: BisonThemePalette,
    predictiveEchoUnderlines: Boolean,
) {
    val cellWidth = gridFit.cellWidthPx
    val cellHeight = gridFit.cellHeightPx
    val firstCol = gridFit.firstVisibleCol
    val firstRow = gridFit.firstVisibleRow
    val endCol = min(frame.width.toInt(), firstCol + gridFit.visibleCols)
    val endRow = min(frame.height.toInt(), firstRow + gridFit.visibleRows)
    if (endCol <= firstCol || endRow <= firstRow || frame.cells.isEmpty()) return

    // Pass 1: Draw contiguous cell backgrounds and line decorations per row
    for (row in firstRow until endRow) {
        val yPx = row * cellHeight
        var col = firstCol
        while (col < endCol) {
            val cell = frame.cellAt(col, row)
            if (cell == null || cell.skip) {
                col++
                continue
            }

            val rawFg = TerminalColorResolver.resolveForeground(cell.fg, palette, isDim = cell.isDim)
            val rawBg = TerminalColorResolver.resolveBackground(cell.bg, palette)
            val fgColor = if (cell.isReverse) rawBg else rawFg
            val bgColor = if (cell.isReverse) rawFg else rawBg

            var runEnd = col + 1
            while (runEnd < endCol) {
                val next = frame.cellAt(runEnd, row) ?: break
                if (next.skip) break
                if (next.fg != cell.fg || next.bg != cell.bg || next.modifier != cell.modifier) break
                runEnd++
            }

            val runCols = runEnd - col
            val xPx = col * cellWidth
            val runWidthPx = runCols * cellWidth

            if (bgColor != palette.terminalBg) {
                drawRect(
                    color = bgColor,
                    topLeft = Offset(xPx, yPx),
                    size = Size(runWidthPx + 0.5f, cellHeight + 0.5f),
                )
            }

            if (cell.isUnderline || (predictiveEchoUnderlines && cell.isPredictedEcho)) {
                val stroke = max(1f, cellHeight * 0.07f)
                val lineY = yPx + cellHeight - stroke
                drawLine(
                    color = fgColor,
                    start = Offset(xPx, lineY),
                    end = Offset(xPx + runWidthPx, lineY),
                    strokeWidth = stroke,
                )
            }

            if (cell.isStrikethrough) {
                val stroke = max(1f, cellHeight * 0.07f)
                val lineY = yPx + cellHeight * 0.52f
                drawLine(
                    color = fgColor,
                    start = Offset(xPx, lineY),
                    end = Offset(xPx + runWidthPx, lineY),
                    strokeWidth = stroke,
                )
            }

            if (cell.isCurlyUnderline) {
                drawCurlyUnderline(
                    startX = xPx,
                    endX = xPx + runWidthPx,
                    baselineY = yPx + cellHeight - 2.dp.toPx(),
                    color = palette.red,
                    scratchPath = scratchPath,
                )
            }

            col = runEnd
        }
    }

    // Pass 2: Draw each non-blank cell strictly at its exact (col * cellWidth, row * cellHeight) slot
    // so variable-width fallback glyphs or font rounding can never accumulate drift or overlap across columns.
    for (row in firstRow until endRow) {
        val yPx = row * cellHeight
        for (col in firstCol until endCol) {
            val cell = frame.cellAt(col, row) ?: continue
            if (cell.skip) continue
            val symbol = cell.symbol
            if (symbol.isEmpty() || symbol == " ") continue

            val rawFg = TerminalColorResolver.resolveForeground(cell.fg, palette, isDim = cell.isDim)
            val rawBg = TerminalColorResolver.resolveBackground(cell.bg, palette)
            val fgColor = if (cell.isReverse) rawBg else rawFg
            val xPx = col * cellWidth

            val firstCode = symbol[0].code
            if (symbol.length == 1 && firstCode in 0x2500..0x259F) {
                if (drawBoxOrBlockElement(
                        code = firstCode,
                        cellX = xPx,
                        cellY = yPx,
                        cellWidth = cellWidth,
                        cellHeight = cellHeight,
                        color = fgColor,
                        isBold = cell.isBold,
                    )
                ) {
                    continue
                }
            }

            val layoutResult = if (symbol.length == 1) {
                asciiGlyphCache.lookup(
                    code = firstCode,
                    isBold = cell.isBold,
                    isItalic = cell.isItalic,
                )
            } else {
                null
            } ?: run {
                val glyphStyle = when {
                    cell.isBold && cell.isItalic -> boldItalicStyle
                    cell.isBold -> boldStyle
                    cell.isItalic -> italicStyle
                    else -> normalStyle
                }
                textMeasurer.measure(
                    text = symbol,
                    style = glyphStyle,
                    softWrap = false,
                    maxLines = 1,
                )
            }
            val offsetX = xPx + max(0f, (cellWidth - layoutResult.size.width) * 0.5f)
            val offsetY = yPx + (cellHeight - layoutResult.size.height) * 0.5f
            drawText(
                textLayoutResult = layoutResult,
                color = fgColor,
                topLeft = Offset(offsetX, offsetY),
            )
        }
    }
}

private fun isHeavyBoxChar(code: Int): Boolean = when (code) {
    0x2501, 0x2503, 0x250F, 0x2513, 0x2517, 0x251B, 0x2523, 0x252B, 0x2533, 0x253B, 0x254B -> true
    else -> false
}

private fun DrawScope.drawBoxOrBlockElement(
    code: Int,
    cellX: Float,
    cellY: Float,
    cellWidth: Float,
    cellHeight: Float,
    color: Color,
    isBold: Boolean,
): Boolean {
    val midX = cellX + cellWidth * 0.5f
    val midY = cellY + cellHeight * 0.5f
    val rightX = cellX + cellWidth + 0.5f
    val bottomY = cellY + cellHeight + 0.5f
    val stroke = if (isBold || isHeavyBoxChar(code)) {
        max(1.8f, cellHeight * 0.12f)
    } else {
        max(1.1f, cellHeight * 0.07f)
    }

    fun hLine(x1: Float, x2: Float) {
        drawLine(color = color, start = Offset(x1, midY), end = Offset(x2, midY), strokeWidth = stroke)
    }
    fun vLine(y1: Float, y2: Float) {
        drawLine(color = color, start = Offset(midX, y1), end = Offset(midX, y2), strokeWidth = stroke)
    }

    return when (code) {
        // Horizontal lines
        0x2500, 0x2501, in 0x2504..0x2509, 0x254C, 0x254D, 0x2550, 0x2574, 0x2576, 0x2578, 0x257A, 0x257C, 0x257E -> {
            hLine(cellX, rightX)
            true
        }
        // Vertical lines
        0x2502, 0x2503, 0x2506, 0x2507, 0x250A, 0x250B, 0x254E, 0x254F, 0x2551, 0x2575, 0x2577, 0x2579, 0x257B, 0x257D, 0x257F -> {
            vLine(cellY, bottomY)
            true
        }
        // Top-left corners (┌ ┏ ╔ ╭)
        in 0x250C..0x250F, in 0x2552..0x2554, 0x256D -> {
            hLine(midX, rightX)
            vLine(midY, bottomY)
            true
        }
        // Top-right corners (┐ ┓ ╗ ╮)
        in 0x2510..0x2513, in 0x2555..0x2557, 0x256E -> {
            hLine(cellX, midX)
            vLine(midY, bottomY)
            true
        }
        // Bottom-left corners (└ ┗ ╚ ╰)
        in 0x2514..0x2517, in 0x2558..0x255A, 0x2570 -> {
            vLine(cellY, midY)
            hLine(midX, rightX)
            true
        }
        // Bottom-right corners (┘ ┛ ╝ ╯)
        in 0x2518..0x251B, in 0x255B..0x255D, 0x256F -> {
            vLine(cellY, midY)
            hLine(cellX, midX)
            true
        }
        // Left tees (├ ┣ ╠)
        in 0x251C..0x2523, in 0x255E..0x2560 -> {
            vLine(cellY, bottomY)
            hLine(midX, rightX)
            true
        }
        // Right tees (┤ ┫ ╣)
        in 0x2524..0x252B, in 0x2561..0x2563 -> {
            vLine(cellY, bottomY)
            hLine(cellX, midX)
            true
        }
        // Top tees (┬ ┳ ╦)
        in 0x252C..0x2533, in 0x2564..0x2566 -> {
            hLine(cellX, rightX)
            vLine(midY, bottomY)
            true
        }
        // Bottom tees (┴ ┻ ╩)
        in 0x2534..0x253B, in 0x2567..0x2569 -> {
            hLine(cellX, rightX)
            vLine(cellY, midY)
            true
        }
        // Crosses (┼ ╋ ╬)
        in 0x253C..0x254B, in 0x256A..0x256C -> {
            hLine(cellX, rightX)
            vLine(cellY, bottomY)
            true
        }
        // Block elements
        0x2580 -> {
            drawRect(color = color, topLeft = Offset(cellX, cellY), size = Size(cellWidth + 0.5f, cellHeight * 0.5f))
            true
        }
        in 0x2581..0x2588 -> {
            val frac = (code - 0x2580).toFloat() / 8f
            val h = cellHeight * frac
            drawRect(color = color, topLeft = Offset(cellX, cellY + cellHeight - h), size = Size(cellWidth + 0.5f, h + 0.5f))
            true
        }
        in 0x2589..0x258F -> {
            val frac = (0x2590 - code).toFloat() / 8f
            drawRect(color = color, topLeft = Offset(cellX, cellY), size = Size(cellWidth * frac + 0.5f, cellHeight + 0.5f))
            true
        }
        0x2590 -> {
            drawRect(color = color, topLeft = Offset(midX, cellY), size = Size(cellWidth * 0.5f + 0.5f, cellHeight + 0.5f))
            true
        }
        0x2591 -> {
            drawRect(color = color.copy(alpha = 0.25f), topLeft = Offset(cellX, cellY), size = Size(cellWidth + 0.5f, cellHeight + 0.5f))
            true
        }
        0x2592 -> {
            drawRect(color = color.copy(alpha = 0.50f), topLeft = Offset(cellX, cellY), size = Size(cellWidth + 0.5f, cellHeight + 0.5f))
            true
        }
        0x2593 -> {
            drawRect(color = color.copy(alpha = 0.75f), topLeft = Offset(cellX, cellY), size = Size(cellWidth + 0.5f, cellHeight + 0.5f))
            true
        }
        else -> false
    }
}

private fun DrawScope.drawCurlyUnderline(
    startX: Float,
    endX: Float,
    baselineY: Float,
    color: Color,
    scratchPath: Path,
) {
    val waveLength = 6.dp.toPx().coerceAtLeast(4f)
    val amplitude = 1.5.dp.toPx()
    scratchPath.rewind()
    scratchPath.moveTo(startX, baselineY)
    var x = startX
    var up = true
    while (x < endX) {
        val nextX = min(x + waveLength / 2f, endX)
        val midX = (x + nextX) / 2f
        val controlY = if (up) baselineY - amplitude else baselineY + amplitude
        scratchPath.quadraticTo(midX, controlY, nextX, baselineY)
        x = nextX
        up = !up
    }
    drawPath(path = scratchPath, color = color, style = Stroke(width = 1.2.dp.toPx()))
}

/**
 * Draws the border and the scrollbar of [pane]. [scale] is the scale of the grid. The border and the scrollbar
 * become thinner with the cells, so they cover the same part of a cell at each scale.
 */
private fun DrawScope.drawPaneChrome(
    pane: PaneSurfacePane,
    cellWidth: Float,
    cellHeight: Float,
    scale: Float,
    palette: BisonThemePalette,
) {
    val left = pane.rect.x.toInt() * cellWidth
    val top = pane.rect.y.toInt() * cellHeight
    val width = pane.rect.width.toInt() * cellWidth
    val height = pane.rect.height.toInt() * cellHeight

    val borderColor = when {
        pane.agentStatus == AgentStatus.Blocked -> palette.red
        pane.focused -> palette.accent
        else -> palette.text.copy(alpha = 0.18f)
    }
    val fullStrokeWidth = if (pane.focused || pane.agentStatus == AgentStatus.Blocked) {
        2.dp.toPx()
    } else {
        1.dp.toPx()
    }
    val strokeWidth = max(1f, fullStrokeWidth * scale)

    drawRect(
        color = borderColor,
        topLeft = Offset(left + strokeWidth / 2f, top + strokeWidth / 2f),
        size = Size(max(0f, width - strokeWidth), max(0f, height - strokeWidth)),
        style = Stroke(width = strokeWidth),
    )

    // Per-pane scrollbar when scrollback exists
    val maxScrollback = pane.scroll.maxScrollback.toInt()
    val offsetFromBottom = pane.scroll.offsetFromBottom.toInt()
    if (maxScrollback > 0 || offsetFromBottom > 0) {
        val viewportRows = max(1, pane.scroll.viewportRows.toInt().takeIf { it > 0 } ?: pane.rect.height.toInt())
        val totalRows = max(viewportRows + 1, maxScrollback + viewportRows)
        val thumbFraction = (viewportRows.toFloat() / totalRows.toFloat()).coerceIn(0.1f, 0.9f)
        val thumbHeight = height * thumbFraction
        val scrollFraction = (offsetFromBottom.toFloat() / max(1, maxScrollback).toFloat()).coerceIn(0f, 1f)
        val thumbTop = top + (height - thumbHeight) * (1f - scrollFraction)
        val barWidth = max(1f, 3.dp.toPx() * scale)
        drawRoundRect(
            color = palette.accent.copy(alpha = 0.65f),
            topLeft = Offset(left + width - barWidth - 2.dp.toPx() * scale, thumbTop),
            size = Size(barWidth, thumbHeight),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(barWidth / 2f),
        )
    }
}

/**
 * Returns the scroll offset (lines from the bottom) after [lineDelta] lines from [current]. A
 * positive [lineDelta] moves up into the history. The result is in `0..maxOffset`. When
 * [maxOffset] is 0 (not known), only the bottom limit applies.
 */
internal fun nextPaneScrollOffset(current: Int, lineDelta: Int, maxOffset: Int): Int {
    val next = (current.toLong() + lineDelta).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    return if (maxOffset > 0) next.coerceAtMost(maxOffset) else next
}

private fun DrawScope.drawCursor(
    col: Int,
    row: Int,
    shape: CursorShape,
    cellWidth: Float,
    cellHeight: Float,
    palette: BisonThemePalette,
) {
    val x = col * cellWidth
    val y = row * cellHeight
    when (shape) {
        CursorShape.Block -> {
            drawRect(
                color = palette.accent.copy(alpha = 0.72f),
                topLeft = Offset(x, y),
                size = Size(cellWidth, cellHeight),
            )
        }
        CursorShape.Underline -> {
            val h = max(2.dp.toPx(), cellHeight * 0.14f)
            drawRect(
                color = palette.accent,
                topLeft = Offset(x, y + cellHeight - h),
                size = Size(cellWidth, h),
            )
        }
        CursorShape.Bar -> {
            val w = max(2.dp.toPx(), cellWidth * 0.16f)
            drawRect(
                color = palette.accent,
                topLeft = Offset(x, y),
                size = Size(w, cellHeight),
            )
        }
    }
}

private fun DrawScope.drawPopupOverlay(
    popup: com.toxicbakery.app.bison.protocol.ClientShellPopupSurface,
    cellWidth: Float,
    cellHeight: Float,
    baseTextStyle: TextStyle,
    textMeasurer: TextMeasurer,
    palette: BisonThemePalette,
) {
    val left = popup.rect.x.toInt() * cellWidth
    val top = popup.rect.y.toInt() * cellHeight
    val width = popup.rect.width.toInt() * cellWidth
    val height = popup.rect.height.toInt() * cellHeight

    drawRoundRect(
        color = palette.panelBg,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()),
    )
    drawRoundRect(
        color = palette.accent,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()),
        style = Stroke(width = 2.dp.toPx()),
    )
    if (popup.title.isNotBlank()) {
        drawText(
            textMeasurer = textMeasurer,
            text = popup.title,
            topLeft = Offset(left + 8.dp.toPx(), top + 4.dp.toPx()),
            style = baseTextStyle.copy(fontWeight = FontWeight.Bold, color = palette.accent),
        )
    }
}

private fun DrawScope.drawSplitDragPreview(
    split: PaneSurfaceSplit,
    ratio: Float,
    cellWidth: Float,
    cellHeight: Float,
    palette: BisonThemePalette,
) {
    val wsLeft = split.workspaceRect.x.toInt() * cellWidth
    val wsTop = split.workspaceRect.y.toInt() * cellHeight
    val wsWidth = split.workspaceRect.width.toInt() * cellWidth
    val wsHeight = split.workspaceRect.height.toInt() * cellHeight

    if (split.direction == PaneSurfaceSplitDirection.Vertical) {
        val x = wsLeft + wsWidth * ratio
        drawLine(
            color = palette.accent,
            start = Offset(x, wsTop),
            end = Offset(x, wsTop + wsHeight),
            strokeWidth = 3.dp.toPx(),
        )
    } else {
        val y = wsTop + wsHeight * ratio
        drawLine(
            color = palette.accent,
            start = Offset(wsLeft, y),
            end = Offset(wsLeft + wsWidth, y),
            strokeWidth = 3.dp.toPx(),
        )
    }
}
