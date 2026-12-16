package com.zmf.agent.uikit.markdown

/**
 * 数学公式符号表：希腊字母、运算符、关系符、函数名、大运算符、间距、转义与环境名。
 *
 * 仅被同包的 LaTeX 解析器读取；与解析逻辑分开存放，便于查表维护。
 */

/* ------------------------------- 符号表 ------------------------------- */

internal val GREEK: Map<String, String> = mapOf(
    "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ",
    "epsilon" to "ϵ", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η",
    "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ",
    "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ",
    "pi" to "π", "varpi" to "ϖ", "rho" to "ρ", "varrho" to "ϱ",
    "sigma" to "σ", "varsigma" to "ς", "tau" to "τ", "upsilon" to "υ",
    "phi" to "ϕ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
    "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ",
    "Pi" to "Π", "Sigma" to "Σ", "Upsilon" to "Υ", "Phi" to "Φ", "Psi" to "Ψ",
    "Omega" to "Ω"
)

internal val BINARY_OPERATORS: Map<String, String> = mapOf(
    "times" to "×", "cdot" to "·", "div" to "÷", "pm" to "±", "mp" to "∓",
    "ast" to "∗", "star" to "⋆", "circ" to "∘", "bullet" to "•",
    "oplus" to "⊕", "otimes" to "⊗"
)

internal val RELATIONS: Map<String, String> = mapOf(
    "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠",
    "lt" to "<", "gt" to ">", "approx" to "≈", "equiv" to "≡", "sim" to "∼",
    "simeq" to "≃", "cong" to "≅", "propto" to "∝", "to" to "→", "rightarrow" to "→",
    "leftarrow" to "←", "gets" to "←", "Rightarrow" to "⇒", "implies" to "⇒",
    "Leftarrow" to "⇐", "leftrightarrow" to "↔", "iff" to "⟺", "Leftrightarrow" to "⇔",
    "mapsto" to "↦", "in" to "∈", "notin" to "∉", "ni" to "∋", "subset" to "⊂",
    "subseteq" to "⊆", "supset" to "⊃", "supseteq" to "⊇", "perp" to "⊥",
    "parallel" to "∥", "mid" to "∣", "nmid" to "∤", "ll" to "≪", "gg" to "≫",
    "vdash" to "⊢", "models" to "⊨", "prec" to "≺", "succ" to "≻", "asymp" to "≍"
)

internal val MISCELLANEOUS: Map<String, String> = mapOf(
    "infty" to "∞", "partial" to "∂", "nabla" to "∇", "forall" to "∀", "exists" to "∃",
    "nexists" to "∄", "neg" to "¬", "lnot" to "¬", "emptyset" to "∅", "varnothing" to "∅",
    "dots" to "…", "ldots" to "…", "cdots" to "⋯", "dotsb" to "⋯", "vdots" to "⋮",
    "ddots" to "⋱", "prime" to "′", "hbar" to "ℏ", "ell" to "ℓ", "Re" to "ℜ",
    "Im" to "ℑ", "aleph" to "ℵ", "angle" to "∠", "triangle" to "△", "square" to "□",
    "blacksquare" to "■", "checkmark" to "✓", "dag" to "†", "ddag" to "‡",
    "land" to "∧", "wedge" to "∧", "lor" to "∨", "vee" to "∨", "cup" to "∪",
    "cap" to "∩", "setminus" to "∖", "wr" to "≀", "langle" to "⟨", "rangle" to "⟩",
    "lceil" to "⌈", "rceil" to "⌉", "lfloor" to "⌊", "rfloor" to "⌋",
    "lvert" to "|", "rvert" to "|", "lVert" to "‖", "rVert" to "‖",
    "vert" to "|", "Vert" to "‖", "|" to "‖"
)

internal val FUNCTIONS: Set<String> = setOf(
    "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
    "sinh", "cosh", "tanh", "coth", "log", "ln", "lg", "exp", "det", "dim",
    "deg", "gcd", "ker", "arg", "hom", "Pr", "mod", "bmod"
)

/** 大运算符：文本、上下限是否排在正上下方、字号倍率。 */
internal val BIG_OPERATORS: Map<String, Triple<String, Boolean, Float>> = mapOf(
    "sum" to Triple("∑", true, 1.35f),
    "prod" to Triple("∏", true, 1.35f),
    "coprod" to Triple("∐", true, 1.35f),
    "int" to Triple("∫", false, 1.3f),
    "iint" to Triple("∬", false, 1.3f),
    "iiint" to Triple("∭", false, 1.3f),
    "oint" to Triple("∮", false, 1.3f),
    "lim" to Triple("lim", true, 1f),
    "max" to Triple("max", true, 1f),
    "min" to Triple("min", true, 1f),
    "sup" to Triple("sup", true, 1f),
    "inf" to Triple("inf", true, 1f),
    "limsup" to Triple("lim sup", true, 1f),
    "liminf" to Triple("lim inf", true, 1f)
)

/** 仅作间距或排版开关的命令。 */
internal val SPACINGS: Map<String, Float> = mapOf(
    " " to 0.25f, "," to 0.166f, ";" to 0.277f, ":" to 0.222f, "!" to -0.166f,
    ">" to 0.222f, "quad" to 1f, "qquad" to 2f
)

internal val NO_OPS: Set<String> = setOf(
    "displaystyle", "textstyle", "scriptstyle", "limits", "nolimits",
    "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr",
    "biggl", "biggr", "Biggl", "Biggr"
)

internal val ESCAPED_SYMBOLS: Map<String, String> = mapOf(
    "{" to "{", "}" to "}", "%" to "%", "$" to "$", "&" to "&",
    "_" to "_", "#" to "#", "|" to "‖"
)

internal val DOUBLE_STRUCK: Map<Char, Char> = mapOf(
    'R' to 'ℝ', 'N' to 'ℕ', 'Z' to 'ℤ', 'Q' to 'ℚ', 'C' to 'ℂ',
    'P' to 'ℙ', 'H' to 'ℍ'
)

internal val ENVIRONMENTS: Map<String, MathKind> = mapOf(
    "matrix" to MathKind.MATRIX,
    "pmatrix" to MathKind.PMATRIX,
    "bmatrix" to MathKind.BMATRIX,
    "Bmatrix" to MathKind.BBRACE,
    "vmatrix" to MathKind.VMATRIX,
    "Vmatrix" to MathKind.DOUBLEV,
    "aligned" to MathKind.ALIGNED,
    "align" to MathKind.ALIGNED,
    "align*" to MathKind.ALIGNED,
    "split" to MathKind.ALIGNED
)

