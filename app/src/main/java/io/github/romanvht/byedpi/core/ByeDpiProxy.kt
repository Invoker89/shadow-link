package io.github.romanvht.byedpi.core

class ByeDpiProxy {
    companion object {
        init {
            System.loadLibrary("byedpi")
        }
    }

    fun setLogPath(path: String?) = jniSetLogPath(path)

    fun setStartupNote(note: String?) = jniSetStartupNote(note)

    fun startProxy(args: Array<String>): Int = jniStartProxy(args)

    fun stopProxy(): Int {
        return jniStopProxy()
    }

    private external fun jniSetLogPath(path: String?)

    private external fun jniSetStartupNote(note: String?)

    private external fun jniStartProxy(args: Array<String>): Int
    private external fun jniStopProxy(): Int
}
