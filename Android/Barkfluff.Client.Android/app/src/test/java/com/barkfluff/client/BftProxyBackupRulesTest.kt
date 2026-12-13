package com.barkfluff.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class BftProxyBackupRulesTest {
    @Test
    fun `encrypted proxy and app lock preferences are excluded from backup and device transfer`() {
        val resources = File("src/main/res/xml")
        val fullBackup = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(resources, "backup_rules.xml"))
        val dataExtraction = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(resources, "data_extraction_rules.xml"))
        val manifest = File("src/main/AndroidManifest.xml").readText()

        assertEquals("full-backup-content", fullBackup.documentElement.tagName)
        val backupTargets = listOf(
            fullBackup.documentElement,
            dataExtraction.getElementsByTagName("cloud-backup").item(0),
            dataExtraction.getElementsByTagName("device-transfer").item(0),
        )
        backupTargets.forEach { target ->
            assertHasPreferenceExclusion(target, "bft_proxy_secure_prefs.xml")
            assertHasPreferenceExclusion(target, "barkfluff_app_lock_secure_prefs.xml")
            assertHasPreferenceExclusion(target, "barkfluff_app_lock_settings.xml")
        }
        assertTrue(manifest.contains("android:fullBackupContent=\"@xml/backup_rules\""))
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
    }

    private fun assertHasPreferenceExclusion(parent: org.w3c.dom.Node, path: String) {
        val children = parent.childNodes
        assertTrue("No preference exclusion for $path under ${parent.nodeName}", (0 until children.length).any { index ->
            val child = children.item(index)
            child.nodeName == "exclude" &&
                child.attributes?.getNamedItem("domain")?.nodeValue == "sharedpref" &&
                child.attributes?.getNamedItem("path")?.nodeValue == path
        })
    }
}
