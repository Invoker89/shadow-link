package com.shadow.linknet

/** Session labels remain available on Android versions that hide the VPN owner UID. */
internal object LinkNetVpnSessionLabels {
    private val session = Regex(
        "(?<![A-Za-z0-9_-])(Nova(?:Opera|Vless|List|Dns|Tor)?VPN)(?:-stop)?(?![A-Za-z0-9_-])",
        RegexOption.IGNORE_CASE,
    )

    fun backendFor(label: String): String? = when (session.find(label)?.groupValues?.get(1)?.lowercase()) {
        "novavpn" -> LinkNetVpnService.BACKEND_WARP
        "novaoperavpn" -> LinkNetVpnService.BACKEND_OPERA
        "novavlessvpn" -> LinkNetVpnService.BACKEND_VLESS
        "novalistvpn" -> LinkNetVpnService.BACKEND_NOVA
        "novadnsvpn" -> LinkNetVpnService.BACKEND_DNS
        "novatorvpn" -> LinkNetVpnService.BACKEND_TOR
        else -> null
    }

    fun isNova(label: String): Boolean = backendFor(label) != null
}
