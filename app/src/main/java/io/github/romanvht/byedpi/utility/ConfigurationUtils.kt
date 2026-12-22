package io.github.romanvht.byedpi.utility

import android.content.Context
import io.github.romanvht.byedpi.core.ByeDpiProxyCmdPreferences
import io.github.romanvht.byedpi.data.Configuration
import java.io.File

fun testConfiguration(context: Context, command: String, host: String, port: Int): Configuration {
    val args = ByeDpiProxyCmdPreferences(context, command, host, port).args.toMutableList()
    val (commandHost, commandPort) = args.checkIpAndPortInArgs()
    // В тестовом proxy-режиме системный DNS отдаёт для googlevideo нерабочие
    // 64.233.x. Подменяем резолв картой адресов, полученных через Google DoH
    // по тому же проверяемому прокси (заполняется в TestService перед тестом).
    if (args.none { it == "--host-map" }) {
        args.add("--host-map")
        args.add(File(context.filesDir, "proxytest-hostmap.txt").absolutePath)
    }
    return Configuration(args, commandHost ?: host, commandPort?.toInt() ?: port)
}
