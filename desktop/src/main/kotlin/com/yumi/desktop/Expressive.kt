package com.yumi.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mydrop.vpn.ui.components.rememberEmojiText
import com.mydrop.vpn.ui.theme.KickerStyle

/*
 * The shared furniture, after YouCloud's ExpressiveComponents.
 *
 * What makes it expressive is motion and shape, not decoration: a pressed control sinks and rounds
 * on a spring, a switched-on one squares off and bounces, and every surface is glass with no rim.
 * The one ring left is the one that says "this is the selected one".
 */

/** The shape scale, a step rounder than stock Material 3 (DESIGN.md, "Формы"). */
object Radii {
    val small = 12.dp
    val medium = 16.dp
    val large = 24.dp
    val largeIncreased = 28.dp
    val extraLarge = 32.dp
    val extraLargeIncreased = 36.dp
    val extraExtraLarge = 44.dp
}

val PanelShape = RoundedCornerShape(Radii.extraLarge)
val TileShape = RoundedCornerShape(Radii.largeIncreased)
val RowShape = RoundedCornerShape(Radii.large)
val PillShape = RoundedCornerShape(percent = 50)

/** Springs, not curves: everything settles. */
object Springs {
    /** A tile or button under the pointer: sinks and rounds. */
    fun <T> press() = spring<T>(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow)
    /** A switch turned on: squares off with a bounce. */
    fun <T> toggle() = spring<T>(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow)
    /** Something moved into place by the user's choice. */
    fun <T> settle() = spring<T>(dampingRatio = 0.86f, stiffness = 320f)
}

/** Colour changes on switches and plates take 300 ms, as YouCloud's do. */
fun <T> colorTween() = tween<T>(300)

/**
 * The press response: 0.95 and a spring back. Applied to the layer, so a pressed tile never
 * re-measures its neighbours.
 */
@Composable
fun Modifier.pressMorph(interaction: MutableInteractionSource, enabled: Boolean = true): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed && enabled) 0.95f else 1f, Springs.press(), label = "press")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/** A pane of glass with a page's worth of padding in it. */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = PanelShape,
    tint: Color = glassTint(),
    padding: PaddingValues = PaddingValues(22.dp),
    spacing: Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.glass(shape, tint).padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

/** The spaced capitals over a block. */
@Composable
fun Kicker(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text.uppercase(), modifier, style = KickerStyle, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** A panel's title, with an optional kicker over it. */
@Composable
fun SectionTitle(title: String, kicker: String? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (kicker != null) Kicker(kicker)
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

internal val RegularPageHeaderHeight = 184.dp
internal val CompactContentTop = 172.dp
internal val LocalCompactLayout = staticCompositionLocalOf { false }
internal val LocalDenseLayout = staticCompositionLocalOf { false }
internal val LocalCompactContentTop = staticCompositionLocalOf { CompactContentTop }

@Composable internal fun pageHeaderHeight(): Dp =
    animateDpAsState(if (LocalCompactLayout.current) LocalCompactContentTop.current - 88.dp else RegularPageHeaderHeight, tween(220), label = "page-header-height").value

@Composable internal fun pagePosterStyle(compact: Boolean = LocalCompactLayout.current, tight: Boolean = false): androidx.compose.ui.text.TextStyle {
    val size by animateFloatAsState(if (compact) 26f else if (tight) 36f else 46f, tween(220), label = "page-title-size")
    val line by animateFloatAsState(if (compact) 32f else if (tight) 44f else 54f, tween(220), label = "page-title-line")
    return MaterialTheme.typography.displayLarge.copy(fontSize = size.sp, lineHeight = line.sp)
}

/** A single header island, on the same grid as the connection poster. */
@Composable
fun PageTitle(title: String, subtitle: String? = null, description: String? = null, controlsBelow: Boolean = false, actions: (@Composable RowScope.() -> Unit)? = null) {
    val compact = LocalCompactLayout.current
    val baseHeight = pageHeaderHeight()
    val extraHeight by animateDpAsState(if (compact && !controlsBelow && actions == null) 76.dp else 0.dp, tween(220), label = "page-description-height")
    val headerHeight = baseHeight + extraHeight
    val poster = pagePosterStyle()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stackActions = actions != null && maxWidth < 850.dp
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().height(headerHeight).testTag("page-header")
                .glass(PanelShape, glassTint()).padding(if (compact) 12.dp else 22.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Text(rememberEmojiText((subtitle ?: "Yumi Desktop").uppercase(), 12.sp),
                        style = KickerStyle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                    Text(title, Modifier.testTag("page-title"), style = poster,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (description != null && (!compact || (!controlsBelow && actions == null))) {
                        Spacer(Modifier.height(8.dp))
                        Text(description, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (compact) 3 else 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!stackActions && actions != null) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
            }
            if (stackActions) Row(Modifier.fillMaxWidth().height(64.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically, content = checkNotNull(actions))
        }
    }
}

/**
 * What went wrong, said the way YouCloud says it: a matte card, an icon in a cookie, what happened
 * in a person's words, and the one thing to do about it in the accent. Never a red plate.
 */
@Composable
fun TroubleNote(
    icon: ImageVector,
    title: String,
    body: String?,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: () -> Unit = {},
    detail: String? = null,
) {
    GlassPanel(modifier, shape = TileShape, padding = PaddingValues(18.dp), spacing = 10.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(
                Modifier.size(44.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(MaterialTheme.colorScheme.tertiaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onTertiaryContainer)
            }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        }
        if (body != null) Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (detail != null) Text(
            detail,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (action != null) AccentButton(action, onClick = onAction)
    }
}

/** The one loud action of a panel: accent fill, 20 dp corners that round further when pressed. */
@Composable
fun AccentButton(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateDpAsState(if (pressed) 26.dp else 20.dp, Springs.press(), label = "accent-corner")
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp).pressMorph(interaction, enabled),
        shape = RoundedCornerShape(corner),
        interactionSource = interaction,
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** A quiet action on glass: a tonal pill, no outline. */
@Composable
fun QuietButton(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 44.dp).pressMorph(interaction, enabled),
        shape = PillShape,
        interactionSource = interaction,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/**
 * YouCloud's panel icon button: a circle; switched on it takes the accent and squares off to a
 * corner of 30 % of its size, with a bounce. Pressing it sinks it.
 */
@Composable
fun PanelIconButton(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    checked: Boolean = false,
    size: Dp = 56.dp,
    enabled: Boolean = true,
    /** The corner, in per cent of the size, once switched on: 30 squares it off, 50 keeps the circle. */
    checkedCorner: Int = 30,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateFloatAsState(
        when {
            checked -> checkedCorner.toFloat()
            pressed -> 40f
            else -> 50f
        },
        Springs.toggle(),
        label = "icon-corner",
    )
    val scale by animateFloatAsState(if (checked) 1.0f else if (pressed) 0.95f else 1f, Springs.toggle(), label = "icon-scale")
    val container by animateColorAsState(
        when {
            checked -> MaterialTheme.colorScheme.primary
            hovered -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "icon-container",
    )
    val content by animateColorAsState(
        if (checked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        colorTween(),
        label = "icon-content",
    )
    Box(
        modifier
            .size(size)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(percent = corner.toInt()))
            .background(container)
            .hoverable(interaction)
            .clickable(interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, Modifier.size(if (size < 40.dp) 20.dp else 24.dp), tint = content)
    }
}

/** A setting that is on or off: the words, the hint under them, the switch at the end. */
@Composable
fun SwitchRow(title: String, checked: Boolean, hint: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    // Not clipped: the words start at the row's very edge, and a rounded clip there shaved the
    // first letter of every line.
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(interaction, indication = null, enabled = enabled) { onChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange, enabled = enabled, interactionSource = interaction)
    }
}

/** One choice out of a few, as pills: the chosen one in the accent, the rest a quiet plate.
 *  Wraps rather than overflowing: adapter names are as long as Windows says they are. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> ChoiceRow(label: String?, options: List<T>, selected: T, text: @Composable (T) -> String, onSelect: (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (label != null) Kicker(label)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                val chosen = option == selected
                val interaction = remember { MutableInteractionSource() }
                val container by animateColorAsState(
                    if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f),
                    colorTween(),
                    label = "choice",
                )
                val content by animateColorAsState(
                    if (chosen) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    colorTween(),
                    label = "choice-content",
                )
                Box(
                    Modifier
                        .pressMorph(interaction)
                        .clip(PillShape)
                        .background(container)
                        .clickable(interaction, indication = null) { onSelect(option) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(text(option), style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
                }
            }
        }
    }
}

/**
 * A text field on glass: a quiet plate with no outline, and a ring only while it is being typed in
 * — the one place the design keeps a ring for something that is not selected.
 */
@Composable
fun GlassField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    label: String? = null,
    leading: ImageVector? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    isError: Boolean = false,
    shape: androidx.compose.ui.graphics.Shape = if (singleLine) PillShape else RowShape,
    containerColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isLightTheme()) 0.05f else 0.07f),
    singleLineHeight: Dp? = null,
    textStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyLarge,
    trailing: (@Composable () -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val ring by animateColorAsState(
        when {
            isError -> MaterialTheme.colorScheme.error
            focused -> MaterialTheme.colorScheme.primary
            else -> Color.Transparent
        },
        colorTween(),
        label = "field-ring",
    )
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) Kicker(label, color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            minLines = minLines,
            textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (singleLine && singleLineHeight != null) Modifier.height(singleLineHeight) else Modifier)
                        .clip(shape)
                        .background(containerColor)
                        .border(BorderStroke(1.5.dp, ring), shape)
                        .padding(
                            start = 16.dp,
                            end = if (trailing != null) 8.dp else 16.dp,
                            top = if (singleLine && singleLineHeight != null) 0.dp else if (singleLine) 13.dp else 14.dp,
                            bottom = if (singleLine && singleLineHeight != null) 0.dp else if (singleLine) 13.dp else 14.dp,
                        ),
                    verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (leading != null) Icon(leading, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty() && placeholder != null) Text(
                            placeholder,
                            style = textStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            maxLines = if (singleLine) 1 else minLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                        inner()
                    }
                    if (trailing != null) trailing()
                }
            },
        )
    }
}

/** A small plate on a panel: a fact, not a control. */
@Composable
fun Plate(text: String, modifier: Modifier = Modifier, loud: Boolean = false) {
    Text(
        text,
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (loud) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        style = MaterialTheme.typography.labelSmall,
        color = if (loud) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}

/**
 * A live-state dot that keeps its colour moving with the state.
 *
 * **Anti-slop rule (Exception-Based UI):** NEVER use [StateDot] for normal, healthy, or static
 * positive states (e.g. "Active", "Ready", "Available", "Connected" on healthy rows, or header
 * counters). Reserve strictly for the single global tunnel indicator or genuine transient/error
 * states where an icon or progress indicator is not clearer.
 */
@Composable
fun StateDot(color: Color, size: Dp = 9.dp) {
    val animated by animateColorAsState(color, colorTween(), label = "dot")
    Box(Modifier.size(size).clip(CircleShape).background(animated))
}

/* ── Material 3 Expressive Shape Grammar Primitives ("Calm M3E") ─────────────────────────── */

private val M3FilterChipShape = RoundedCornerShape(8.dp)
private val SegmentedTrackShape = RoundedCornerShape(12.dp)
private val SegmentedTrackItemShape = RoundedCornerShape(9.dp)

/**
 * Shape for a horizontal segment in a Material 3 Expressive Connected Button Group:
 * outer corners use [outer] (default 16 dp) and inner seam corners use [inner] (default 4 dp).
 * When [count] <= 1, returns a uniform [outer] rounded rectangle.
 */
internal fun connectedSegmentShape(
    index: Int,
    count: Int,
    outer: Dp = 16.dp,
    inner: Dp = 4.dp,
): RoundedCornerShape = when {
    count <= 1 -> RoundedCornerShape(outer)
    index <= 0 -> RoundedCornerShape(topStart = outer, bottomStart = outer, topEnd = inner, bottomEnd = inner)
    index >= count - 1 -> RoundedCornerShape(topStart = inner, bottomStart = inner, topEnd = outer, bottomEnd = outer)
    else -> RoundedCornerShape(inner)
}

/**
 * Shape for a vertical zone in a Material 3 Expressive Segmented Container:
 * outer edges use [outer] (default 24 dp) and inner seams use [inner] (default 6 dp).
 */
internal fun connectedVerticalShape(
    index: Int,
    count: Int,
    outer: Dp = 24.dp,
    inner: Dp = 6.dp,
): RoundedCornerShape = when {
    count <= 1 -> RoundedCornerShape(outer)
    index <= 0 -> RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = inner, bottomEnd = inner)
    index >= count - 1 -> RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = outer, bottomEnd = outer)
    else -> RoundedCornerShape(inner)
}

/**
 * Official Material 3 Filter Chip (`8.dp` rounded rectangle — never `PillShape`).
 *
 * Uses a subtle `outlineVariant` 1 dp border ONLY when unselected, switching to a borderless
 * `primaryContainer` tonal fill with a leading [Icons.Rounded.Check] when selected.
 */
@Composable
internal fun M3FilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    showSelectedCheck: Boolean = true,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val container by animateColorAsState(
        when {
            !enabled && selected -> scheme.primaryContainer.copy(alpha = 0.45f)
            !enabled -> Color.Transparent
            selected && hovered -> lerp(scheme.primaryContainer, scheme.primary, if (light) 0.10f else 0.14f)
            selected -> scheme.primaryContainer
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.06f else 0.09f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "m3-filter-chip-bg",
    )
    val content by animateColorAsState(
        when {
            !enabled -> scheme.onSurface.copy(alpha = 0.38f)
            selected -> scheme.onPrimaryContainer
            hovered -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        },
        colorTween(),
        label = "m3-filter-chip-fg",
    )
    val outline by animateColorAsState(
        when {
            selected -> Color.Transparent
            !enabled -> scheme.outlineVariant.copy(alpha = if (light) 0.36f else 0.26f)
            hovered -> scheme.outlineVariant.copy(alpha = if (light) 0.70f else 0.56f)
            else -> scheme.outlineVariant.copy(alpha = if (light) 0.78f else 0.62f)
        },
        colorTween(),
        label = "m3-filter-chip-outline",
    )
    val iconToShow = if (selected && showSelectedCheck) Icons.Rounded.Check else leadingIcon

    Row(
        modifier
            .defaultMinSize(minHeight = 32.dp)
            .semantics { this.selected = selected }
            .pressMorph(interaction, enabled)
            .clip(M3FilterChipShape)
            .background(container)
            .then(if (!selected) Modifier.border(BorderStroke(1.dp, outline), M3FilterChipShape) else Modifier)
            .hoverable(interaction, enabled = enabled)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Checkbox, onClick = onClick)
            .padding(
                start = if (iconToShow != null) 9.dp else 12.dp,
                end = 12.dp,
                top = 4.dp,
                bottom = 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (iconToShow != null) {
            Icon(iconToShow, null, Modifier.size(15.dp), tint = content)
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Recessed Material 3 Expressive segmented track (`12.dp` outer / `3.dp` inset padding) housing
 * mutually exclusive [SegmentedTrackItem] segments (`9.dp` concentric radius).
 */
@Composable
internal fun SegmentedTrack(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isLightTheme()) 0.055f else 0.075f),
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .clip(SegmentedTrackShape)
            .background(containerColor)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * A single segment inside [SegmentedTrack] (`9.dp` concentric radius, smooth [colorTween] + [pressMorph]).
 */
@Composable
internal fun RowScope.SegmentedTrackItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    weight: Float? = 1f,
    horizontalPadding: Dp = 10.dp,
    verticalPadding: Dp = 6.dp,
    selectedContainerColor: Color = MaterialTheme.colorScheme.primary,
    selectedContentColor: Color = MaterialTheme.colorScheme.onPrimary,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val container by animateColorAsState(
        when {
            selected -> selectedContainerColor
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.06f else 0.08f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "segmented-track-bg",
    )
    val content by animateColorAsState(
        when {
            selected -> selectedContentColor
            hovered -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        },
        colorTween(),
        label = "segmented-track-fg",
    )
    val weightedModifier = if (weight != null) modifier.weight(weight) else modifier

    Box(
        weightedModifier
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(SegmentedTrackItemShape)
            .background(container)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Material 3 Expressive Square Toolbar Button (`12.dp` resting corner with spring press-morph).
 * Visually distinguishes utility and secondary toolbar actions from full-pill primary CTAs.
 */
@Composable
internal fun SquareToolbarButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    size: Dp = 36.dp,
    tonal: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val corner by animateDpAsState(
        if (pressed && enabled) 15.dp else 12.dp,
        Springs.press(),
        label = "square-toolbar-corner",
    )
    val shape = RoundedCornerShape(corner)
    val container by animateColorAsState(
        when {
            !enabled -> scheme.onSurface.copy(alpha = if (light) 0.04f else 0.05f)
            destructive && hovered -> scheme.errorContainer
            destructive && tonal -> scheme.errorContainer.copy(alpha = if (light) 0.88f else 0.76f)
            destructive -> scheme.onSurface.copy(alpha = if (light) 0.06f else 0.085f)
            tonal && hovered -> lerp(scheme.primaryContainer, scheme.primary, if (light) 0.10f else 0.14f)
            tonal -> scheme.primaryContainer
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.11f else 0.14f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.065f else 0.085f)
        },
        colorTween(),
        label = "square-toolbar-bg",
    )
    val content by animateColorAsState(
        when {
            !enabled -> scheme.onSurface.copy(alpha = 0.38f)
            destructive && (hovered || tonal) -> scheme.onErrorContainer
            destructive -> scheme.error
            tonal -> scheme.onPrimaryContainer
            hovered -> scheme.onSurface
            else -> if (label != null) scheme.onSurface else scheme.onSurfaceVariant
        },
        colorTween(),
        label = "square-toolbar-fg",
    )

    if (label == null) {
        Box(
            modifier
                .size(size)
                .pressMorph(interaction, enabled)
                .clip(shape)
                .background(container)
                .hoverable(interaction, enabled = enabled)
                .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription, Modifier.size(if (size < 34.dp) 17.dp else 19.dp), tint = content)
        }
    } else {
        Row(
            modifier
                .defaultMinSize(minHeight = size)
                .pressMorph(interaction, enabled)
                .clip(shape)
                .background(container)
                .hoverable(interaction, enabled = enabled)
                .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 13.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                icon,
                if (contentDescription != label) contentDescription else null,
                Modifier.size(17.dp),
                tint = content,
            )
            Text(
                label,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Segment button for a `2.dp`-spaced Material 3 Expressive Connected Button Group.
 * Pass [shape] from [connectedSegmentShape] so outer edges round cleanly while inner seams tighten.
 */
@Composable
internal fun ConnectedGroupButton(
    label: String?,
    icon: ImageVector?,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tonal: Boolean = false,
    selected: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    height: Dp = 36.dp,
    contentDescription: String? = label,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val active = selected || tonal
    val container by animateColorAsState(
        when {
            !enabled -> scheme.onSurface.copy(alpha = if (light) 0.04f else 0.05f)
            destructive && hovered -> scheme.errorContainer
            destructive && active -> scheme.errorContainer.copy(alpha = if (light) 0.88f else 0.78f)
            destructive -> scheme.onSurface.copy(alpha = if (light) 0.06f else 0.085f)
            active && hovered -> lerp(scheme.primaryContainer, scheme.primary, if (light) 0.10f else 0.14f)
            active -> scheme.primaryContainer
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.11f else 0.14f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.06f else 0.085f)
        },
        colorTween(),
        label = "connected-group-bg",
    )
    val content by animateColorAsState(
        when {
            !enabled -> scheme.onSurface.copy(alpha = 0.38f)
            destructive && (hovered || active) -> scheme.onErrorContainer
            destructive -> scheme.onSurfaceVariant
            active -> scheme.onPrimaryContainer
            hovered -> scheme.onSurface
            else -> if (label != null) scheme.onSurface else scheme.onSurfaceVariant
        },
        colorTween(),
        label = "connected-group-fg",
    )
    val iconOnly = label == null

    Row(
        modifier
            .height(height)
            .then(if (iconOnly) Modifier.defaultMinSize(minWidth = height) else Modifier)
            .semantics {
                if (selected) this.selected = true
                if (icon == null && label == null && contentDescription != null) {
                    this.contentDescription = contentDescription
                }
            }
            .pressMorph(interaction, enabled)
            .clip(shape)
            .background(container)
            .hoverable(interaction, enabled = enabled)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(
                horizontal = when {
                    iconOnly -> 8.dp
                    icon != null -> 12.dp
                    else -> 14.dp
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) {
            Icon(
                icon,
                if (label == null || contentDescription != label) contentDescription else null,
                Modifier.size(if (height <= 32.dp) 16.dp else 18.dp),
                tint = content,
            )
        }
        if (label != null) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = if (height >= 38.dp) 13.sp else 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Crisp `10.dp` dropdown trigger with a trailing chevron — visually distinct from `8.dp` outlined
 * [M3FilterChip]s and full-pill primary CTAs. Accepts [shape] (e.g. [connectedSegmentShape] with
 * `outer = 10.dp, inner = 4.dp`) when paired inside a connected selector group.
 */
@Composable
internal fun DropdownTriggerButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    emojiText: Boolean = false,
    shape: RoundedCornerShape = RoundedCornerShape(10.dp),
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val container by animateColorAsState(
        when {
            selected && hovered -> lerp(scheme.primaryContainer, scheme.primary, if (light) 0.10f else 0.14f)
            selected -> scheme.primaryContainer
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.11f else 0.14f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.065f else 0.09f)
        },
        colorTween(),
        label = "dropdown-trigger-bg",
    )
    val content by animateColorAsState(
        if (selected) scheme.onPrimaryContainer else scheme.onSurface,
        colorTween(),
        label = "dropdown-trigger-fg",
    )
    val chevronTint by animateColorAsState(
        when {
            selected -> scheme.onPrimaryContainer
            hovered -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        },
        colorTween(),
        label = "dropdown-trigger-chevron",
    )

    Row(
        modifier
            .defaultMinSize(minHeight = 32.dp)
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(shape)
            .background(container)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(
                start = if (leadingIcon != null) 9.dp else 11.dp,
                end = 7.dp,
                top = 4.dp,
                bottom = 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, null, Modifier.size(15.dp), tint = content)
        }
        if (emojiText) {
            Text(
                rememberEmojiText(label, 12.5.sp),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.Rounded.ArrowDropDown, null, Modifier.size(16.dp), tint = chevronTint)
    }
}

/**
 * Explicit tooltip placement outside the hovered component.
 *
 * Compose Desktop's [TooltipPlacement.ComponentRect] centers a 2×popup rect on [anchor] and
 * aligns the popup inside it: `Top*` places the popup ABOVE [anchor], `Bottom*` places it BELOW
 * [anchor], `Start` places it LEFT of [anchor], and `End` places it RIGHT of [anchor].
 */
internal enum class TooltipPosition {
    AboveCenter,
    AboveStartAligned,
    AboveEndAligned,
    BelowCenter,
    BelowStartAligned,
    BelowEndAligned,
    LeftCenter,
    RightCenter,
}

internal const val DefaultTooltipDelayMillis = 500

@OptIn(ExperimentalFoundationApi::class)
internal fun tooltipPlacementFor(
    position: TooltipPosition,
    gap: Dp = 8.dp,
): TooltipPlacement.ComponentRect = when (position) {
    TooltipPosition.AboveCenter -> TooltipPlacement.ComponentRect(
        anchor = Alignment.TopCenter,
        alignment = Alignment.TopCenter,
        offset = DpOffset(0.dp, -gap),
    )
    TooltipPosition.AboveStartAligned -> TooltipPlacement.ComponentRect(
        anchor = Alignment.TopStart,
        alignment = Alignment.TopEnd,
        offset = DpOffset(0.dp, -gap),
    )
    TooltipPosition.AboveEndAligned -> TooltipPlacement.ComponentRect(
        anchor = Alignment.TopEnd,
        alignment = Alignment.TopStart,
        offset = DpOffset(0.dp, -gap),
    )
    TooltipPosition.BelowCenter -> TooltipPlacement.ComponentRect(
        anchor = Alignment.BottomCenter,
        alignment = Alignment.BottomCenter,
        offset = DpOffset(0.dp, gap),
    )
    TooltipPosition.BelowStartAligned -> TooltipPlacement.ComponentRect(
        anchor = Alignment.BottomStart,
        alignment = Alignment.BottomEnd,
        offset = DpOffset(0.dp, gap),
    )
    TooltipPosition.BelowEndAligned -> TooltipPlacement.ComponentRect(
        anchor = Alignment.BottomEnd,
        alignment = Alignment.BottomStart,
        offset = DpOffset(0.dp, gap),
    )
    TooltipPosition.LeftCenter -> TooltipPlacement.ComponentRect(
        anchor = Alignment.CenterStart,
        alignment = Alignment.CenterStart,
        offset = DpOffset(-gap, 0.dp),
    )
    TooltipPosition.RightCenter -> TooltipPlacement.ComponentRect(
        anchor = Alignment.CenterEnd,
        alignment = Alignment.CenterEnd,
        offset = DpOffset(gap, 0.dp),
    )
}

private val TooltipShape = RoundedCornerShape(8.dp)
private val MultilineTooltipShape = RoundedCornerShape(10.dp)

/**
 * Compact, quiet desktop tooltip surface — clearly reads as a lightweight hint rather than a CTA pill.
 *
 * Uses a deep tinted charcoal surface in dark themes (avoiding bright white `inverseSurface` pills)
 * and a crisp dark-tinted surface in light themes, with subtle drop shadow and zero decorative borders.
 */
@Composable
internal fun TooltipBubble(
    text: String,
    modifier: Modifier = Modifier,
    maxWidth: Dp = 320.dp,
    multiline: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val container = if (light) {
        scheme.inverseSurface.copy(alpha = 0.93f)
    } else {
        lerp(scheme.surfaceContainerLowest, scheme.surfaceContainerLow, 0.72f).copy(alpha = 0.95f)
    }
    val contentColor = if (light) {
        scheme.inverseOnSurface
    } else {
        scheme.onSurface.copy(alpha = 0.94f)
    }
    Surface(
        modifier = modifier,
        shape = if (multiline) MultilineTooltipShape else TooltipShape,
        color = container,
        shadowElevation = if (light) 6.dp else 10.dp,
    ) {
        Text(
            text,
            Modifier
                .widthIn(max = maxWidth)
                .padding(
                    horizontal = if (multiline) 12.dp else 10.dp,
                    vertical = if (multiline) 8.dp else 5.dp,
                ),
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = contentColor,
        )
    }
}

/**
 * Shared desktop tooltip wrapper that keeps every popup cleanly outside its anchor component
 * with a quiet, compact desktop tooltip bubble and non-twitchy hover delay.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun YumiTooltipArea(
    text: String,
    position: TooltipPosition,
    modifier: Modifier = Modifier,
    gap: Dp = 8.dp,
    delayMillis: Int = DefaultTooltipDelayMillis,
    maxWidth: Dp = 320.dp,
    multiline: Boolean = false,
    tooltipTag: String? = null,
    content: @Composable () -> Unit,
) {
    TooltipArea(
        tooltip = {
            TooltipBubble(
                text = text,
                modifier = if (tooltipTag != null) Modifier.testTag(tooltipTag) else Modifier,
                maxWidth = maxWidth,
                multiline = multiline,
            )
        },
        modifier = modifier,
        delayMillis = delayMillis,
        tooltipPlacement = tooltipPlacementFor(position, gap),
        content = content,
    )
}
