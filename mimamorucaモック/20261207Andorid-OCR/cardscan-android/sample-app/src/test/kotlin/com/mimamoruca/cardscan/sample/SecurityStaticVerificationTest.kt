package com.mimamoruca.cardscan.sample

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Automated security checks:
 * 1. Ensures :cardscan and :sample-app code never uses SharedPreferences, DataStore,
 *    ClipboardManager, SQLite/Room, SavedStateHandle, rememberSaveable, android.util.Log,
 *    or file-writing APIs.
 * 2. Ensures merged AndroidManifest files in :cardscan modules and :sample-app do not grant
 *    android.permission.INTERNET, and :sample-app enforces allowBackup="false".
 */
class SecurityStaticVerificationTest {

    private fun findProjectRoot(): File {
        var dir: File = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (true) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile ?: break
        }
        error("Could not locate project root containing settings.gradle.kts from ${System.getProperty("user.dir")}")
    }

    private fun stripComments(source: String): String {
        val withoutBlockComments = source.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        return withoutBlockComments.replace(Regex("//.*"), "")
    }

    @Test
    fun cardscanSourcesContainNoPersistenceOrClipboardApis() {
        val root = findProjectRoot()
        val cardscanSourceDirs = listOf(
            File(root, "cardscan/core/src/main"),
            File(root, "cardscan/googlepay/src/main"),
            File(root, "cardscan/mlkit/src/main"),
            File(root, "cardscan/mlkit/src/debug"),
            File(root, "cardscan/mlkit/src/release"),
            File(root, "cardscan/googlepay/src/debug"),
            File(root, "cardscan/googlepay/src/release"),
        )

        val forbiddenTokens = listOf(
            "SharedPreferences",
            "getSharedPreferences",
            "DataStore",
            "preferencesDataStore",
            "ClipboardManager",
            "CLIPBOARD_SERVICE",
            "ClipData",
            "openFileOutput",
            "FileOutputStream",
            "FileWriter",
            "writeText(",
            "writeBytes(",
            "SQLiteDatabase",
            "RoomDatabase",
            "SavedStateHandle",
            "android.util.Log",
        )

        val violations = mutableListOf<String>()
        for (dir in cardscanSourceDirs) {
            if (!dir.exists()) continue
            dir.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    val codeOnly = stripComments(file.readText())
                    for (token in forbiddenTokens) {
                        // Debug build tooling (docs/指示文_Android_デバッグ.md, 3) may log, but only from
                        // the dedicated debug-source-set logger files, which never receive card data.
                        if (token == "android.util.Log" && file.isAllowedDebugLogger(root)) continue
                        if (codeOnly.contains(token)) {
                            violations.add("${file.relativeTo(root)} contains forbidden token '$token'")
                        }
                    }
                }
        }

        assertTrue(
            "Security static scan found forbidden API usage:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun sampleAppSourcesContainNoCardPersistenceOrClipboardApis() {
        val root = findProjectRoot()
        val sampleMainDir = File(root, "sample-app/src/main")

        val forbiddenTokens = listOf(
            "SharedPreferences",
            "getSharedPreferences",
            "DataStore",
            "ClipboardManager",
            "CLIPBOARD_SERVICE",
            "SavedStateHandle",
            "rememberSaveable",
            "openFileOutput",
            "FileOutputStream",
            "android.util.Log",
        )

        val violations = mutableListOf<String>()
        sampleMainDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .forEach { file ->
                val codeOnly = stripComments(file.readText())
                for (token in forbiddenTokens) {
                    if (codeOnly.contains(token)) {
                        violations.add("${file.relativeTo(root)} contains forbidden token '$token'")
                    }
                }
            }

        assertTrue(
            "Sample app security scan found forbidden API usage:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun debugLoggingExistsOnlyInDebugSourceSetsAndNeverReceivesOcrText() {
        val root = findProjectRoot()
        val violations = mutableListOf<String>()
        root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" }
            .filter { it.isFile && it.extension == "kt" && "/src/" in it.invariantSeparatorsPath }
            // Skip test source sets (test, testDebug, testRelease, androidTest).
            .filter { !Regex("/src/(test|androidTest)[A-Za-z]*/").containsMatchIn(it.invariantSeparatorsPath) }
            .forEach { file ->
                val code = stripComments(file.readText())
                if (code.contains("android.util.Log") && !file.isAllowedDebugLogger(root)) {
                    violations += "${file.relativeTo(root)} uses android.util.Log outside the allowed debug loggers"
                }
                if (code.contains("CardScanDebug") && "/src/debug/" !in file.invariantSeparatorsPath) {
                    violations += "${file.relativeTo(root)} mentions the CardScanDebug tag outside src/debug"
                }
                // OCR text must never reach logcat: it is only shown masked on the debug panel.
                // Looks at each log call (up to the end of its argument list, across lines).
                Regex("""(CardScanDebugLog\.[dw]|GooglePayDebugLog\.[dw]|SampleDebug\.log|Log\.[dw])\s*[({][\s\S]{0,600}?(\n\s*[)}]|[)}]\s*\n)""")
                    .findAll(code)
                    .filter { call ->
                        Regex("""lastRawText|rawText|recognizedText|visionText\.text|\btext\.text\b(?!\.length)""")
                            .containsMatchIn(call.value)
                    }
                    .forEach { violations += "${file.relativeTo(root)} may log OCR text: ${it.value}" }
            }

        assertTrue(
            "Debug logging rule violated:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    private fun File.isAllowedDebugLogger(root: File): Boolean {
        val path = relativeTo(root).invariantSeparatorsPath
        return path in setOf(
            "cardscan/mlkit/src/debug/kotlin/com/mimamoruca/cardscan/mlkit/CardScanDebugLog.kt",
            "cardscan/googlepay/src/debug/kotlin/com/mimamoruca/cardscan/googlepay/GooglePayDebugLog.kt",
            "sample-app/src/debug/kotlin/com/mimamoruca/cardscan/sample/SampleDebug.kt",
        )
    }

    @Test
    fun sampleAppManifestDisablesBackup() {
        val root = findProjectRoot()
        val manifest = File(root, "sample-app/src/main/AndroidManifest.xml").readText()
        assertTrue(
            "sample-app AndroidManifest.xml must declare android:allowBackup=\"false\"",
            manifest.contains("android:allowBackup=\"false\""),
        )
    }

    @Test
    fun cardscanMergedManifestsDoNotGrantInternetPermission() {
        val root = findProjectRoot()
        val androidNs = "http://schemas.android.com/apk/res/android"
        val toolsNs = "http://schemas.android.com/tools"

        val libraryManifests = listOf(
            File(root, "cardscan/googlepay/build/intermediates/merged_manifest/debug/processDebugManifest/AndroidManifest.xml"),
            File(root, "cardscan/mlkit/build/intermediates/merged_manifest/debug/processDebugManifest/AndroidManifest.xml"),
        )

        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }

        for (manifestFile in libraryManifests) {
            assertTrue(
                "Expected merged library manifest at ${manifestFile.relativeTo(root)}",
                manifestFile.exists(),
            )
            val doc = factory.newDocumentBuilder().parse(manifestFile)
            val permissions = doc.getElementsByTagName("uses-permission")
            for (i in 0 until permissions.length) {
                val elem = permissions.item(i) as Element
                val name = elem.getAttributeNS(androidNs, "name")
                val toolsNode = elem.getAttributeNS(toolsNs, "node")
                if (name == "android.permission.INTERNET") {
                    assertTrue(
                        "Library manifest ${manifestFile.relativeTo(root)} must not grant INTERNET permission",
                        toolsNode == "remove",
                    )
                }
            }
        }

        val appMergedManifest = File(
            root,
            "sample-app/build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml",
        )
        assertTrue(
            "Expected merged app manifest at ${appMergedManifest.relativeTo(root)}",
            appMergedManifest.exists(),
        )
        val appDoc = factory.newDocumentBuilder().parse(appMergedManifest)
        val appPermissions = appDoc.getElementsByTagName("uses-permission")
        for (i in 0 until appPermissions.length) {
            val elem = appPermissions.item(i) as Element
            val name = elem.getAttributeNS(androidNs, "name")
            assertFalse(
                "Final merged app manifest must not contain INTERNET permission",
                name == "android.permission.INTERNET",
            )
        }
    }
}
