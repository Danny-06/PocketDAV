package com.pocketdav.app.service

import java.io.File

/**
 * Writes a "PocketDAV tools" folder into the shared folder while the server runs. It holds
 * double-clickable Windows scripts (map a drive, raise the 50 MB limit…) so nothing has to be typed
 * on the PC. The folder is removed again when sharing stops.
 *
 * Scripts never contain the password: `net use` asks for it.
 */
object WindowsTools {

    const val FOLDER = "PocketDAV tools"

    private const val MAP_SMB = "Connect as fast drive (SMB).bat"
    private const val MAP_DAV = "Connect as drive (WebDAV).bat"
    private const val BIG_FILES = "Allow files over 50 MB (WebDAV).bat"
    private const val DISCONNECT = "Disconnect drives.bat"
    private const val BROWSER = "Open in browser (play videos).url"
    private const val README = "Read me.txt"
    private val ALL = listOf(MAP_SMB, MAP_DAV, BIG_FILES, DISCONNECT, BROWSER, README)

    data class Params(
        val ip: String?,
        val davPort: Int,
        val davUser: String?,      // null when WebDAV needs no sign-in
        val davLetter: String,
        val smbPort: Int?,         // null when SMB is off
        val smbUser: String,
        val smbLetter: String,
        val smbShare: String,
    )

    fun write(root: File, p: Params): Boolean = runCatching {
        val dir = File(root, FOLDER)
        if (!dir.isDirectory && !dir.mkdir()) return false
        val files = LinkedHashMap<String, String>()
        if (p.ip != null) {
            if (p.smbPort != null) files[MAP_SMB] = mapScript(
                letter = p.smbLetter,
                what = "SMB",
                command = "net use ${p.smbLetter}: \"\\\\${p.ip}\\${p.smbShare}\" /TCPPORT:${p.smbPort} /user:${p.smbUser} /persistent:yes",
                extraHelp = listOf("  - this PC runs Windows 11 version 24H2 or newer (older versions: use the WebDAV script)"),
            )
            files[MAP_DAV] = mapScript(
                letter = p.davLetter,
                what = "WebDAV",
                command = "net use ${p.davLetter}: \"\\\\${p.ip}@${p.davPort}\\DavWWWRoot\"" +
                    (p.davUser?.let { " /user:$it" } ?: "") + " /persistent:yes",
                extraHelp = emptyList(),
            )
            files[DISCONNECT] = disconnectScript(listOfNotNull(p.davLetter, p.smbLetter.takeIf { p.smbPort != null }).distinct())
            files[BROWSER] = lines("[InternetShortcut]", "URL=http://${p.ip}:${p.davPort}/")
        }
        files[BIG_FILES] = BIG_FILES_SCRIPT
        files[README] = readme(p)
        for ((name, text) in files) File(dir, name).writeText(text, Charsets.US_ASCII)
        ALL.filter { it !in files }.forEach { File(dir, it).delete() }
        true
    }.getOrDefault(false)

    /** Deletes only the files this app wrote, then the folder if nothing else is in it. */
    fun remove(root: File) {
        runCatching {
            val dir = File(root, FOLDER)
            if (!dir.isDirectory) return
            ALL.forEach { File(dir, it).delete() }
            dir.delete() // fails harmlessly if the user put their own files inside
        }
    }

    private fun lines(vararg l: String) = l.joinToString("\r\n", postfix = "\r\n")

    private fun mapScript(letter: String, what: String, command: String, extraHelp: List<String>) = lines(
        "@echo off",
        "title PocketDAV - connect drive $letter:",
        "echo Connecting drive $letter: to your phone ($what)...",
        "echo If asked, type the password shown in the PocketDAV app (it stays invisible while you type).",
        "echo.",
        command,
        "if errorlevel 1 goto failed",
        "echo.",
        "echo Done. Opening $letter: ...",
        "start \"\" explorer.exe $letter:\\",
        "timeout /t 3 >nul",
        "exit /b 0",
        ":failed",
        "echo.",
        "echo Could not connect. Check that:",
        "echo   - sharing is turned on in the PocketDAV app",
        "echo   - this PC and the phone are on the same network",
        "echo   - drive $letter: is not already in use (you can change the letter in the app's Settings)",
        *extraHelp.map { "echo $it" }.toTypedArray(),
        "echo.",
        "pause",
    )

    private fun disconnectScript(letters: List<String>) = lines(
        "@echo off",
        "title PocketDAV - disconnect",
        *letters.map { "net use $it: /delete /y" }.toTypedArray(),
        "echo.",
        "pause",
    )

    // Copies itself to %TEMP% first: the elevated copy can't read the network share, and restarting
    // the WebClient service would cut off a script that is running from a WebDAV drive.
    private val BIG_FILES_SCRIPT = lines(
        "@echo off",
        "title PocketDAV - allow files over 50 MB",
        "fltmc >nul 2>&1",
        "if errorlevel 1 goto elevate",
        "echo Raising the Windows WebDAV file size limit from 50 MB to 4 GB...",
        "reg add \"HKLM\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters\" /v FileSizeLimitInBytes /t REG_DWORD /d 4294967295 /f",
        "if errorlevel 1 goto failed",
        "echo Restarting the WebClient service (WebDAV drives reconnect by themselves)...",
        "net stop WebClient /y >nul 2>&1",
        "net start WebClient",
        "echo.",
        "echo Done. You only need to do this once on this PC.",
        "pause",
        "exit /b 0",
        ":elevate",
        "echo Windows will now ask for administrator permission...",
        "copy /y \"%~f0\" \"%TEMP%\\pocketdav-allow-big-files.bat\" >nul",
        "powershell -NoProfile -Command \"Start-Process -FilePath (Join-Path \$env:TEMP 'pocketdav-allow-big-files.bat') -Verb RunAs\"",
        "exit /b 0",
        ":failed",
        "echo.",
        "echo Could not change the setting.",
        "pause",
    )

    private fun readme(p: Params) = lines(
        "PocketDAV tools",
        "===============",
        "",
        "This folder is created by the PocketDAV app while sharing is on, and removed",
        "when sharing is turned off. Double-click a file on your Windows PC:",
        "",
        *(if (p.smbPort != null) arrayOf(
            "$MAP_SMB",
            "    Connects your phone as drive ${p.smbLetter}: using SMB. Fast, videos play at once,",
            "    no file size limit. Needs Windows 11 version 24H2 or newer.",
            "",
        ) else emptyArray()),
        "$MAP_DAV",
        "    Connects your phone as drive ${p.davLetter}: using WebDAV. Works on every Windows",
        "    version, but files are limited to 50 MB until you run the next script.",
        "",
        "$BIG_FILES",
        "    Raises Windows' 50 MB WebDAV limit to 4 GB. Asks for administrator",
        "    permission. Needed once per PC.",
        "",
        "$DISCONNECT",
        "    Removes the drives again.",
        "",
        "$BROWSER",
        "    Opens the phone in your web browser. Click a video to stream it.",
        "",
        "The scripts ask for the password; it is shown in the PocketDAV app.",
        "Windows may show a security warning because the files come from the network.",
    )
}
