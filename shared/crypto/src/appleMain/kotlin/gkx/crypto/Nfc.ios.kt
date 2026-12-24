@file:OptIn(BetaInteropApi::class)

package gkx.crypto

import kotlinx.cinterop.BetaInteropApi
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.precomposedStringWithCanonicalMapping

internal actual fun normalizeNfc(s: String): String =
    NSString.create(string = s).precomposedStringWithCanonicalMapping
