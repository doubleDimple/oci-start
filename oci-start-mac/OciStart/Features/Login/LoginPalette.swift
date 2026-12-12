import SwiftUI

/// Login has its own palette, matching Vue `views/auth/login.scss`.
enum LoginPalette {
    static func bg(_ dark: Bool) -> Color { Color(hex: dark ? "181614" : "f5f4f2") }
    static func panel(_ dark: Bool) -> Color { bg(dark) }
    static func card(_ dark: Bool) -> Color { Color(hex: dark ? "24211e" : "ffffff") }
    static func text(_ dark: Bool) -> Color { Color(hex: dark ? "f5f4f2" : "161513") }
    static func muted(_ dark: Bool) -> Color { Color(hex: dark ? "b7b1aa" : "5c5752") }
    static func line(_ dark: Bool) -> Color { Color(hex: dark ? "514a43" : "c5c0ba") }
    static func primary(_ dark: Bool) -> Color { Color(hex: dark ? "4db8d9" : "00688c") }
    static func highlight(_ dark: Bool) -> Color { primary(dark) }
    static func solid(_ dark: Bool) -> Color { Color(hex: dark ? "f5f4f2" : "312d2a") }
    static func onSolid(_ dark: Bool) -> Color { Color(hex: dark ? "161513" : "ffffff") }
    static func accent(_ dark: Bool) -> Color { Color(hex: dark ? "e06b57" : "c74634") }
    static func input(_ dark: Bool) -> Color { card(dark) }
    static func oauthBg(_ dark: Bool) -> Color { card(dark) }
    static func oauthBorder(_ dark: Bool) -> Color { line(dark) }
    static func tabActiveBg(_ dark: Bool) -> Color { primary(dark).opacity(dark ? 0.14 : 0.08) }
    static func tabActiveText(_ dark: Bool) -> Color { primary(dark) }
    static func divider(_ dark: Bool) -> Color { Color(hex: dark ? "3a3530" : "dfdcd8") }
    static func chipBg(_ dark: Bool) -> Color { card(dark) }
}
