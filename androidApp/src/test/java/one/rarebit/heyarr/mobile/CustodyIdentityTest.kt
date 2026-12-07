package one.rarebit.heyarr.mobile

import one.rarebit.voidwhichbinds.custody.android.CustodyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * What ties an enrolled phone to this app, beyond the library's profile: the `applicationId`
 * (whose `filesDir` and AndroidKeyStore hold the device), and the manifest's pairing filters and
 * `rp.pair_scheme` metadata, which must name the profile's scheme or Cruciform's same-phone handoff
 * lands nowhere. The library cannot see either, so they are pinned here (void-which-binds-kmp#156).
 */
class CustodyIdentityTest {
    private val profile = CustodyProfile.HEYARR
    private val android = "http://schemas.android.com/apk/res/android"

    // Unit tests run with the module directory as the working directory.
    private val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).documentElement

    private fun Element.all(tag: String): List<Element> =
        getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

    @Test
    fun theProfileIsHeyarrsAndUnchanged() {
        assertEquals("heyarr-device.vwb", profile.stateDir)
        assertEquals("heyarr-device.authorising", profile.deviceAlias)
        assertEquals("heyarr.device.vwb.wrap.", profile.secretWrapPrefix)
        assertEquals("heyarr-mobile", profile.pairScheme)
    }

    @Test
    fun theApplicationIdIsUnchanged() {
        val build = File("build.gradle.kts").readText()
        assertTrue("applicationId moved", build.contains("applicationId = \"one.rarebit.heyarr.mobile\""))
        assertTrue("a suffix would move filesDir", !build.contains("applicationIdSuffix"))
    }

    @Test
    fun theManifestFiltersTheProfilesPairingUris() {
        val hosts = manifest.all("data")
            .filter { it.getAttributeNS(android, "scheme") == profile.pairScheme }
            .map { it.getAttributeNS(android, "host") }
            .toSet()
        assertTrue("$hosts", hosts.containsAll(setOf("pair", "pair-done")))
    }

    @Test
    fun theManifestAdvertisesTheProfilesSchemeToCruciform() {
        val meta = manifest.all("meta-data")
            .single { it.getAttributeNS(android, "name") == "one.rarebit.voidwhichbinds.rp.pair_scheme" }
        assertEquals(profile.pairScheme, meta.getAttributeNS(android, "value"))
    }
}
