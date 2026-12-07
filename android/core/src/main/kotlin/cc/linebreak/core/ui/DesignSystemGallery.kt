package cc.linebreak.core.ui

import cc.linebreak.core.motion.Motion
import cc.linebreak.core.motion.MotionRole
import cc.linebreak.core.motion.MotionSpring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Every design-system primitive on one scrolling page, hosted by `:devtools`. */
@Composable
fun DesignSystemGallery(
    modifier: Modifier = Modifier,
    initialTheme: AppTheme = AppTheme.System,
    initialAppearance: AppearanceColorScheme = AppearanceColorScheme.System,
) {
    var theme by remember { mutableStateOf(initialTheme) }
    var appearance by remember { mutableStateOf(initialAppearance) }
    LiNEBREAKTheme(theme = theme, appearance = appearance) {
        Surface(modifier.fillMaxSize(), color = LiNEBREAKTheme.colors.groupedCanvas) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(LiNEBREAKSpacing.screenHorizontal),
                verticalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s24),
            ) {
                Text("Design System", style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.Bold)
                ThemeSection(theme, appearance, onTheme = { theme = it }, onAppearance = { appearance = it })
                ColorsSection()
                TypeSection()
                ButtonsSection()
                NoticesSection()
                RollingNumberSection()
                MotionSection()
                IconsSection()
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s8)) {
        Text(title.uppercase(), style = LiNEBREAKTextStyles.footnote, color = LiNEBREAKTheme.colors.secondaryText)
        Surface(
            Modifier.fillMaxWidth(),
            shape = LiNEBREAKShape.card,
            color = LiNEBREAKTheme.colors.groupedCard,
        ) {
            Column(Modifier.padding(LiNEBREAKSpacing.s16), verticalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s12)) {
                content()
            }
        }
    }
}

@Composable
private fun ThemeSection(
    theme: AppTheme,
    appearance: AppearanceColorScheme,
    onTheme: (AppTheme) -> Unit,
    onAppearance: (AppearanceColorScheme) -> Unit,
) = Section("Theme") {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s8)) {
        AppearanceColorScheme.entries.forEach { option ->
            FilterChip(selected = option == appearance, onClick = { onAppearance(option) }, label = { Text(option.title) })
        }
    }
    val isDark = LiNEBREAKTheme.colors.isDark
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s12)) {
        AppTheme.entries.forEach { option ->
            val variant = rememberThemeDefinition(option).variant(isDark)
            Column(
                Modifier
                    .clickable(role = Role.RadioButton, onClickLabel = option.title) { onTheme(option) }
                    .linebreakTapTarget(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .size(56.dp)
                        .background(variant.swatchCanvas.color, LiNEBREAKShape.circle)
                        .border(if (option == theme) 3.dp else 1.dp, if (option == theme) LiNEBREAKTheme.colors.accent else variant.swatchRing.color, LiNEBREAKShape.circle),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(22.dp).background(variant.swatchAccent.color, LiNEBREAKShape.circle))
                }
                Spacer(Modifier.height(LiNEBREAKSpacing.s6))
                Text(option.title, style = LiNEBREAKTextStyles.caption1)
            }
        }
    }
}

@Composable
private fun ColorsSection() = Section("Colors") {
    val c = LiNEBREAKTheme.colors
    val s = MaterialTheme.colorScheme
    val swatches = listOf(
        "canvas" to c.canvas, "groupedCanvas" to c.groupedCanvas, "groupedCard" to c.groupedCard,
        "userBubble" to c.userBubble, "codeBand" to c.codeBand, "inlineCodeFill" to c.inlineCodeFill,
        "text" to c.text, "secondaryText" to c.secondaryText, "tertiaryText" to c.tertiaryText,
        "border" to c.border, "accent" to c.accent, "link" to c.link, "signal" to c.signal,
        "sendButton" to c.sendButtonBackground, "destructive" to c.destructive, "danger" to c.danger, "warning" to c.warning,
        "syntaxKeyword" to c.syntaxKeyword, "syntaxString" to c.syntaxString, "syntaxNumber" to c.syntaxNumber,
        "syntaxComment" to c.syntaxComment, "syntaxType" to c.syntaxType,
        "diffAddedFill" to c.diffAddedFill, "diffRemovedFill" to c.diffRemovedFill,
        "M3 primary" to s.primary, "M3 secondaryContainer" to s.secondaryContainer,
        "M3 surfaceContainer" to s.surfaceContainer, "M3 surfaceContainerHighest" to s.surfaceContainerHighest,
        "M3 outline" to s.outline, "M3 error" to s.error,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s8), verticalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s8)) {
        swatches.forEach { (name, color) -> Swatch(name, color) }
    }
    Text("Body text at tone 0.7, 0.92, 1.0", style = LiNEBREAKTextStyles.footnote, color = c.secondaryText)
    listOf(0.7, 0.92, 1.0).forEach { tone ->
        Text("The agent finished the refactor.", style = LiNEBREAKTextStyles.body, color = c.bodyText(tone))
    }
}

@Composable
private fun Swatch(name: String, color: Color) {
    Column(Modifier.width(96.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(40.dp)
                .background(color, LiNEBREAKShape.fill)
                .border(1.dp, LiNEBREAKTheme.colors.border, LiNEBREAKShape.fill),
        )
        Text(name, style = LiNEBREAKTextStyles.caption2, color = LiNEBREAKTheme.colors.secondaryText, maxLines = 1)
    }
}

@Composable
private fun TypeSection() = Section("Type (iOS text style → M3 role)") {
    val t = MaterialTheme.typography
    listOf(
        Triple("largeTitle", "displayLarge", t.displayLarge),
        Triple("title1", "headlineLarge", t.headlineLarge),
        Triple("title2", "headlineMedium", t.headlineMedium),
        Triple("title3", "titleLarge", t.titleLarge),
        Triple("headline", "titleMedium", t.titleMedium),
        Triple("body", "bodyLarge", t.bodyLarge),
        Triple("callout", "LiNEBREAKTextStyles.callout", LiNEBREAKTextStyles.callout),
        Triple("subheadline", "bodyMedium", t.bodyMedium),
        Triple("footnote", "bodySmall", t.bodySmall),
        Triple("caption1", "labelMedium", t.labelMedium),
        Triple("caption2", "labelSmall", t.labelSmall),
    ).forEach { (ios, m3, style) -> TypeRow(ios, m3, style) }
    Text("LiNEBREAK", style = TextStyle(fontFamily = LiNEBREAKFonts.monospace, fontWeight = FontWeight.Bold, fontSize = 44.sp))
    Text("linebreak pair", style = LiNEBREAKTextStyles.callout.copy(fontFamily = LiNEBREAKFonts.monospace))
}

@Composable
private fun TypeRow(ios: String, m3: String, style: TextStyle) {
    Column {
        Text(ios.replaceFirstChar { it.uppercase() }, style = style, maxLines = 1)
        Text("$ios · $m3 · ${style.fontSize}", style = LiNEBREAKTextStyles.caption1, color = LiNEBREAKTheme.colors.tertiaryText)
    }
}

@Composable
private fun ButtonsSection() = Section("Buttons & tap targets") {
    Row(horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s12)) {
        LiNEBREAKSecondaryButton("Back", onClick = {}, modifier = Modifier.weight(1f))
        LiNEBREAKPrimaryButton("Next", onClick = {}, modifier = Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s12)) {
        LiNEBREAKSecondaryButton("Cancel", onClick = {}, modifier = Modifier.weight(1f))
        LiNEBREAKPrimaryButton("Delete", onClick = {}, modifier = Modifier.weight(1f), role = LiNEBREAKButtonRole.Destructive)
    }
    LiNEBREAKPrimaryButton("Disabled", onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s12), verticalAlignment = Alignment.CenterVertically) {
        LiNEBREAKIconButton(SFSymbol.Xmark, contentDescription = "Close", onClick = {})
        LiNEBREAKIconButton(SFSymbol.Plus, contentDescription = "Add", onClick = {})
        LiNEBREAKIconButton(SFSymbol.ArrowUp, contentDescription = "Send", onClick = {}, tint = LiNEBREAKTheme.colors.sendButtonBackground)
        LiNEBREAKIconButton(SFSymbol.Ellipsis, contentDescription = "More", onClick = {}, style = LiNEBREAKIconButtonStyle.Standard)
        Box(
            Modifier
                .clickable(role = Role.Button, onClickLabel = "Small glyph") {}
                .linebreakTapTarget()
                .border(1.dp, LiNEBREAKTheme.colors.border),
            contentAlignment = Alignment.Center,
        ) {
            LiNEBREAKIcon(SFSymbol.Gearshape, contentDescription = "Settings", size = LiNEBREAKIconSize.small)
        }
    }
    Text("The outlined box is an 18 dp glyph with its 48 dp target.", style = LiNEBREAKTextStyles.footnote, color = LiNEBREAKTheme.colors.secondaryText)
}

@Composable
private fun NoticesSection() = Section("Notices") {
    LiNEBREAKNotice("Reconnecting to Studio...", tone = LiNEBREAKNoticeTone.progress)
    LiNEBREAKNotice("Couldn’t connect to Studio", action = "Try Again", onClick = {})
    LiNEBREAKNotice("Couldn’t sign in to Studio", tone = LiNEBREAKNoticeTone.attention, symbol = SFSymbol.KeyFill, action = "Pair Again", onClick = {})
    LiNEBREAKNotice("Couldn’t archive 3 sessions", detail = "Couldn’t reach the LiNEBREAK server")
}

@Composable
private fun RollingNumberSection() = Section("Rolling number") {
    var value by remember { mutableIntStateOf(1280) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s12)) {
        RollingNumber(value, style = LiNEBREAKTextStyles.title1)
        RollingNumber("$value subagents · ${value % 7} shells")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s8)) {
        LiNEBREAKSecondaryButton("−37", onClick = { value -= 37 }, modifier = Modifier.weight(1f))
        LiNEBREAKSecondaryButton("+1", onClick = { value += 1 }, modifier = Modifier.weight(1f))
        LiNEBREAKSecondaryButton("+999", onClick = { value += 999 }, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun MotionSection() = Section("Motion roles (enter curve: duration s, bounce → ζ, stiffness)") {
    for (role in MotionRole.entries) {
        MotionRow(role.name, role.spring)
    }
}

@Composable
private fun MotionRow(name: String, spring: MotionSpring) {
    Text(
        "$name  ${spring.duration} s, ${spring.bounce} → ζ ${"%.2f".format(spring.dampingRatio)}, k ${"%.0f".format(spring.stiffness)}",
        style = LiNEBREAKTextStyles.footnote.copy(fontFamily = LiNEBREAKFonts.monospace),
    )
}

@Composable
private fun IconsSection() = Section("Icons (${SFSymbol.entries.size} SF Symbols)") {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s4), verticalArrangement = Arrangement.spacedBy(LiNEBREAKSpacing.s8)) {
        SFSymbol.entries.forEach { symbol ->
            Column(Modifier.width(72.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                LiNEBREAKIcon(symbol, contentDescription = null)
                Text(symbol.sfName, style = LiNEBREAKTextStyles.caption2, color = LiNEBREAKTheme.colors.secondaryText, maxLines = 2)
            }
        }
    }
}

@Preview(name = "Design system · System light", heightDp = 2400)
@Composable
private fun DesignSystemGalleryLightPreview() = DesignSystemGallery(initialAppearance = AppearanceColorScheme.Light)

@Preview(name = "Design system · System dark", heightDp = 2400)
@Composable
private fun DesignSystemGalleryDarkPreview() = DesignSystemGallery(initialAppearance = AppearanceColorScheme.Dark)

@Preview(name = "Design system · LiNEBREAK dark", heightDp = 2400)
@Composable
private fun DesignSystemGalleryLiNEBREAKPreview() =
    DesignSystemGallery(initialTheme = AppTheme.LiNEBREAK, initialAppearance = AppearanceColorScheme.Dark)
