package io.hiki.server

/** True for `/…`, `C:\…`, `C:/…` and `\\server\…`; the server never resolves a data directory against the working dir. */
fun isAbsolutePath(path: String): Boolean =
    path.startsWith("/") || path.startsWith("\\\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/'))

/** `$XDG_DATA_HOME/hiki` if that is absolute (the XDG spec says to ignore a relative one), else `$HOME/.local/share/hiki`. */
internal fun linuxDataDirectory(xdgDataHome: String?, home: String?): String {
    if (xdgDataHome != null && isAbsolutePath(xdgDataHome)) return xdgDataHome.trimEnd('/') + "/hiki"
    require(home != null && isAbsolutePath(home)) { "Neither XDG_DATA_HOME nor HOME is an absolute path; set HIKI_DATA_DIR" }
    return home.trimEnd('/') + "/.local/share/hiki"
}

/** `%APPDATA%\Hiki`. */
internal fun windowsDataDirectory(appData: String?): String {
    require(appData != null && isAbsolutePath(appData)) { "APPDATA is not an absolute path; set HIKI_DATA_DIR" }
    return appData.trimEnd('\\', '/') + "\\Hiki"
}
