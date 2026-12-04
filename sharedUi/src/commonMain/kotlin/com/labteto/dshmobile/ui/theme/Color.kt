package com.labteto.dshmobile.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * DSH Mobile "Ink" design tokens.
 *
 * Ported from the phone mocks in `DSH Mobile — UI Design.html` (screens 01–25, shared UI kit
 * `A · Ink`). The palette is the app's own now rather than a copy of the web GUI's cool-blue
 * neutrals: near-black green-tinted ink for the canvas, one step up for cards, and a single blue
 * accent that states read as "live" instead of decorating.
 *
 * The design ships dark only; [Paper] is the light counterpart, built from the same roles so the
 * two schemes switch without any screen knowing which is on. A warm off-white canvas keeps the
 * restrained, papery feel instead of the clinical white of the previous skin.
 *
 * These are raw values. Screens must not reach for them directly except through
 * [DsColors][com.labteto.dshmobile.ui.theme.DsColors] role tokens, so that a theme preset or an
 * accent choice can restyle the whole app in one place.
 */

// ---- Primitive scales -------------------------------------------------------

object Ds {
    // Ink neutrals (dark). The scale is deliberately cool-green rather than blue: pure grey
    // surfaces read as "dead" next to the accent, and a hint of hue keeps the ink from going flat.
    val Ink00 = Color(0xFFFFFFFF)
    val Ink25 = Color(0xFFF5F6F8)
    val Ink50 = Color(0xFFECEDEF)
    val Ink100 = Color(0xFFDFE1E6)
    val Ink200 = Color(0xFFC9CBD1)
    val Ink300 = Color(0xFFA0A3AB)
    val Ink400 = Color(0xFF80848D)
    val Ink500 = Color(0xFF63666E)
    val Ink600 = Color(0xFF4A4D54)
    val Ink700 = Color(0xFF3A3D46)
    val Ink750 = Color(0xFF2A2C33)
    val Ink800 = Color(0xFF23252C)
    val Ink825 = Color(0xFF1C1E24)
    val Ink850 = Color(0xFF1A1C22)
    val Ink875 = Color(0xFF15161B)
    val Ink900 = Color(0xFF121318)
    val Ink925 = Color(0xFF0F1014)
    val Ink950 = Color(0xFF0B0C0F)
    val Ink975 = Color(0xFF08090B)
    val Ink1000 = Color(0xFF050506)

    // Warm paper scale (light). Not a desaturated copy of the ink scale: the light theme keeps a
    // warm cast so the app still feels like paper under daylight instead of turning sterile white.
    val Paper00 = Color(0xFFFFFFFF)
    val Paper25 = Color(0xFFFCFBF8)
    val Paper50 = Color(0xFFF7F6F2)
    val Paper75 = Color(0xFFF3F1EC)
    val Paper100 = Color(0xFFEFEDE7)
    val Paper150 = Color(0xFFEAE7DF)
    val Paper200 = Color(0xFFE3E0D7)
    val Paper300 = Color(0xFFD5D1C6)
    val Paper400 = Color(0xFFB3AFA3)
    val Paper500 = Color(0xFF9A968D)
    val Paper600 = Color(0xFF7A7770)

    // Caption text on paper. 600 reads 4.1:1 on the canvas, short of the 4.5:1 that 11-12sp text
    // needs, and 650 is already the tertiary label; this sits between them and keeps the caption
    // a shade quieter while clearing 4.5:1 on the canvas and the sheet fill.
    val Paper640 = Color(0xFF716E68)
    val Paper650 = Color(0xFF6F6C66)
    val Paper700 = Color(0xFF5F5C57)
    val Paper800 = Color(0xFF3D3B37)
    val Paper900 = Color(0xFF262420)
    val Paper1000 = Color(0xFF1B1A17)

    // Kept for the components that still read the old primitive names directly (syntax highlighting,
    // the context meter, the running state dot). Values now come from the Ink/Paper scales.
    val Bluish00 = Color(0xFFFFFFFF)
    val Bluish50 = Color(0xFFF7F6F2)
    val Bluish60 = Color(0xFFF3F1EC)
    val Bluish75 = Color(0xFFEFEDE7)
    val Bluish100 = Color(0xFFEAE7DF)
    val Bluish150 = Color(0xFFE9E6DE)
    val Bluish200 = Color(0xFFE3E0D7)
    val Bluish300 = Color(0xFFD5D1C6)
    val Bluish400 = Color(0xFFB3AFA3)
    val Bluish500 = Color(0xFF9A968D)
    val Bluish600 = Color(0xFF7A7770)
    val Bluish700 = Color(0xFF5F5C57)
    val Bluish750 = Color(0xFF3D3B37)
    val Bluish800 = Color(0xFF2A2C33)
    val Bluish850 = Color(0xFF1A1C22)
    val Bluish875 = Color(0xFF15161B)
    val Bluish900 = Color(0xFF121318)
    val Bluish950 = Color(0xFF0B0C0F)
    val Bluish1000 = Color(0xFF050506)

    // Brand blues. "Ink" is the default accent; the rest of the ramp gives hover and soft washes.
    val Deepseek50 = Color(0xFFEFF3FF)
    val Deepseek100 = Color(0xFFE3EBFF)
    val Deepseek200 = Color(0xFFC9D9FF)
    val Deepseek300 = Color(0xFF9DBBFF)
    val Deepseek400 = Color(0xFF82AAFF)
    val Deepseek450 = Color(0xFF6E9BFF)
    val Deepseek500 = Color(0xFF5B8BFA)
    val Deepseek600 = Color(0xFF3D5FE0)
    val Deepseek800 = Color(0xFF1B2A4A)
    val Deepseek900 = Color(0xFF141A2B)

    // Semantic families.
    val Green100 = Color(0xFFE7F6EC)
    val Green400 = Color(0xFF4ADE80)
    val Green500 = Color(0xFF22C55E)
    val Green900 = Color(0xFF12261A)
    val Red50 = Color(0xFFFDF0EE)
    val Red100 = Color(0xFFFDECEA)
    val Red400 = Color(0xFFF87171)
    val Red500 = Color(0xFFEF4444)
    val Red600 = Color(0xFFD92D20)
    val Red900 = Color(0xFF2A1517)
    val Amber100 = Color(0xFFFDF3E2)
    val Amber400 = Color(0xFFF2B04A)
    val Amber500 = Color(0xFFE09A2E)
    val Amber600 = Color(0xFFB45309)
    val Amber900 = Color(0xFF2A2214)

    // Syntax colors. Two ramps because code is the one place where a single scheme-independent
    // palette always looked wrong: pale tokens on near-black, muddy ones on paper.
    val SyntaxConstantLight = Color(0xFF1C7ED6)
    val SyntaxStringLight = Color(0xFF2F9E44)
    val SyntaxCommentLight = Color(0xFF868E96)
    val SyntaxKeywordLight = Color(0xFFD6336C)
    val SyntaxParameterLight = Color(0xFFE8590C)
    val SyntaxFunctionLight = Color(0xFF6741D9)
    val SyntaxPunctuationLight = Color(0xFF495057)
    val SyntaxLinkLight = Color(0xFF1971C2)
    val SyntaxConstantDark = Color(0xFF82AAFF)
    val SyntaxStringDark = Color(0xFF7FD99A)
    val SyntaxCommentDark = Color(0xFF80848D)
    val SyntaxKeywordDark = Color(0xFFC792EA)
    val SyntaxParameterDark = Color(0xFFF2B04A)
    val SyntaxFunctionDark = Color(0xFF82AAFF)
    val SyntaxPunctuationDark = Color(0xFFC9CBD1)
    val SyntaxLinkDark = Color(0xFF9DBBFF)

    // Legacy aliases used by Markdown.kt before the scheme-aware syntax tokens landed. The object
    // has to keep them until that call site moves; they resolve to the dark ramp, the scheme the
    // redesigned app is designed in.
    val SyntaxConstant = SyntaxConstantDark
    val SyntaxString = SyntaxStringDark
    val SyntaxComment = SyntaxCommentDark
    val SyntaxKeyword = SyntaxKeywordDark
    val SyntaxParameter = SyntaxParameterDark
    val SyntaxFunction = SyntaxFunctionDark
    val SyntaxPunctuation = SyntaxPunctuationDark
    val SyntaxLink = SyntaxLinkDark

    // Context meter tints (system / tools / messages).
    val MeterSystem = Color(0xFFA0A3AB)
    val MeterTools = Color(0xFFC792EA)
    val MeterMessages = Color(0xFF6E9BFF)
}

// ---- Semantic aliases: dark (Ink) ------------------------------------------

/** Semantic alias tokens for the dark PRTS Terminal theme. */
object DsDark {
    val bgBase = Color(0xFF07090D)
    val bgLayer1 = Color(0xFF121620)
    val bgLayer2 = Color(0xFF181D29)
    val bgLayer3 = Color(0xFF212838)
    val bgModulePlatform = Color(0xFF181D29)
    val borderL1 = Color(0xFF1A202D)
    val borderL2 = Color(0xFF232B3B)
    val borderL3 = Color(0xFF313B50)
    val brandPrimary = Color(0xFFF4F7FB)
    val onBrandPrimary = Color(0xFF07090D)
    val labelPrimary = Color(0xFFF4F7FB)
    val labelSecondary = Color(0xFFA9B3C4)
    val labelTertiary = Color(0xFF98A4B8)
    val labelCaption = Color(0xFF939FB3)
    val labelDimmed = Color(0xFF444D5E)
    val accent = Color(0xFF38DCF4)
    val onAccent = Color(0xFF041318)
    val accentTertiary = Color(0xFF0E2530)
    val accentHover = Color(0xFF67E8F9)
    val accentBorder = Color(0xFF1E5D6D)
    val onlineStatus = Color(0xFF38DCF4)
    val hover = Color(0x14FFFFFF)
    val hoverSolid = Color(0xFF1C2230)
    val hoverAccent = Color(0x3D22D3EE)
    val active = Color(0x22FFFFFF)
    val dangerHover = Color(0x26F43F5E)
    val buttonPrimaryHover = Color(0xFFFFFFFF)
    val buttonPrimaryDimmed = Color(0xFF2B3242)
    val buttonInfoFill = Color(0xFF22D3EE)
    val buttonInfoHover = Color(0xFF67E8F9)
    val error = Color(0xFFF43F5E)
    val errorSecondary = Color(0xFFFB7185)
    val errorTertiary = Color(0x29F43F5E)
    val errorBorder = Color(0x66F43F5E)
    val success = Color(0xFF22D3EE)
    val successSecondary = Color(0xFF34D399)
    val successTertiary = Color(0xFF0F262E)
    val successBorder = Color(0xFF1C4552)
    val warnLabel = Color(0xFFFACC15)
    val warnText = Color(0xFFFDE047)
    val warn = Color(0xFFE5A424)
    val warnSecondary = Color(0xFFFDE047)
    val warnTertiary = Color(0xFF2B2312)
    val warnBorder = Color(0xFF5C4818)
    val toastBg = Color(0xEE11151E)
    val tooltipBg = Color(0xFF1A202D)
    val userBubble = Color(0xCC141923)
    val userBubbleHighlight = Color(0xFF1D2433)
    val composerCard = Color(0xD811151E)
    val sidebar = Color(0xF20B0E14)
    val sidebarNavActive = Color(0x2222D3EE)
    val sidebarNavAccent = Color(0x2222D3EE)
    val sidebarNavHover = Color(0x12FFFFFF)
    val tipSurface = Color(0xFF141923)
    val codeBlockBg = Color(0xFF0A0D13)
    val codeBlockBanner = Color(0xFF141923)
    val inlineCode = Color(0xFF1B212E)
    val citation = Color(0xFF17232E)
    val markdownTag = Color(0xFF1B212E)
    val overlayMask = Color(0x7805070B)
    val syntaxConstant = Ds.SyntaxConstantDark
    val syntaxString = Ds.SyntaxStringDark
    val syntaxComment = Ds.SyntaxCommentDark
    val syntaxKeyword = Ds.SyntaxKeywordDark
    val syntaxParameter = Ds.SyntaxParameterDark
    val syntaxFunction = Ds.SyntaxFunctionDark
    val syntaxPunctuation = Ds.SyntaxPunctuationDark
    val syntaxLink = Ds.SyntaxLinkDark
}

// ---- Semantic aliases: light (Rhine Lab HQ Archive) -----------------------

/** Semantic alias tokens for the light Rhine Lab HQ Archive theme. */
object DsLight {
    val bgBase = Color(0xFFF2EEE6)
    val bgLayer1 = Color(0xFFFAF7F1)
    val bgLayer2 = Color(0xFFF5F1E9)
    val bgLayer3 = Color(0xFFEAE4D8)
    val bgModulePlatform = Color(0xFFEBE5D9)
    val borderL1 = Color(0xFFE1DCD1)
    val borderL2 = Color(0xFFD5CFC3)
    val borderL3 = Color(0xFFC3BDB0)
    val brandPrimary = Color(0xFF181A18)
    val onBrandPrimary = Color(0xFFF6F3EC)
    val labelPrimary = Color(0xFF181A18)
    val labelSecondary = Color(0xFF4B4F4A)
    val labelTertiary = Color(0xFF5E625C)
    val labelCaption = Color(0xFF636761)
    val labelDimmed = Color(0xFFA8A69D)
    val accent = Color(0xFFE05A1E)
    val onAccent = Color(0xFFFFFFFF)
    val accentTertiary = Color(0xFFFCE9DF)
    val accentHover = Color(0xFFF26F29)
    val accentBorder = Color(0xFFE69D7C)
    val onlineStatus = Color(0xFF0E8A8F)
    val hover = Color(0x0D181A18)
    val hoverSolid = Color(0xFFEBE6DC)
    val hoverAccent = Color(0x24E05A1E)
    val active = Color(0x17181A18)
    val dangerHover = Color(0x14C9372C)
    val buttonPrimaryHover = Color(0xFF2D302D)
    val buttonPrimaryDimmed = Color(0xFFE5DFD3)
    val buttonInfoFill = Color(0xFFE05A1E)
    val buttonInfoHover = Color(0xFFF26F29)
    val error = Color(0xFFC9372C)
    val errorSecondary = Color(0xFFDC2626)
    val errorTertiary = Color(0x1CC9372C)
    val errorBorder = Color(0x55C9372C)
    val success = Color(0xFF0E8A8F)
    val successSecondary = Color(0xFF149E99)
    val successTertiary = Color(0x1C0E8A8F)
    val successBorder = Color(0x520E8A8F)
    val warnLabel = Color(0xFFB45309)
    val warnText = Color(0xFF8A4A06)
    val warn = Color(0xFFC46A08)
    val warnSecondary = Color(0xFFE09A2E)
    val warnTertiary = Color(0xFFFBF0DF)
    val warnBorder = Color(0xFFE0B472)
    val toastBg = Color(0xF0181A18)
    val tooltipBg = Color(0xFF262826)
    val userBubble = Color(0xE8FFFDF9)
    val userBubbleHighlight = Color(0xFFEFEAE0)
    val composerCard = Color(0xEBFAF7F1)
    val sidebar = Color(0xF5F6F2EA)
    val sidebarNavActive = Color(0x1CE05A1E)
    val sidebarNavAccent = Color(0x1CE05A1E)
    val sidebarNavHover = Color(0x0D181A18)
    val tipSurface = Color(0xFFF5F1E9)
    val codeBlockBg = Color(0xFFECE7DD)
    val codeBlockBanner = Color(0xFFE4DED2)
    val inlineCode = Color(0xFFE7E1D5)
    val citation = Color(0x1CE05A1E)
    val markdownTag = Color(0xFFE7E1D5)
    val overlayMask = Color(0x42181A18)
    val syntaxConstant = Ds.SyntaxConstantLight
    val syntaxString = Ds.SyntaxStringLight
    val syntaxComment = Ds.SyntaxCommentLight
    val syntaxKeyword = Ds.SyntaxKeywordLight
    val syntaxParameter = Ds.SyntaxParameterLight
    val syntaxFunction = Ds.SyntaxFunctionLight
    val syntaxPunctuation = Ds.SyntaxPunctuationLight
    val syntaxLink = Ds.SyntaxLinkLight
}
