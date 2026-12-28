package com.lumi.camera.shotplan

import android.security.keystore.KeyPermanentlyInvalidatedException
import com.lumi.camera.TestPreferences
import com.lumi.camera.ui.ModelAddressField
import java.security.KeyStoreException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.*
import org.junit.Test

class ModelSettingsSecurityTest {
    private val config = ModelConfig("https://a.example/v1", "vision", "test-value")
    private val disk = TestPreferences()
    private val keys = object : ModelKeys {
        val values = mutableMapOf<String, SecretKey>()
        var failure: Exception? = null
        override fun get(alias: String): SecretKey? {
            failure?.let { throw it }
            return values[alias]
        }
        override fun create(alias: String): SecretKey =
            KeyGenerator.getInstance("AES").generateKey().also { values[alias] = it }
        override fun delete(alias: String) { values.remove(alias) }
    }
    private val store = ModelConfigStore(disk.prefs, keys)

    @Test fun onlyValidEquivalentOriginsKeepCredentials() {
        assertTrue(sameModelOrigin(config.address, "https://A.example:443/v2", true))
        for (other in listOf("https://b.example", "http://a.example", "https://a.example:8443", "https://", "")) {
            assertFalse(sameModelOrigin(config.address, other, true))
            assertNotNull(ModelConfig(other, config.model, "").validationError(true))
        }
    }

    @Test fun editingOriginDiscardsOldSecureFieldAndRequiresReentry() {
        val form = ModelAddressField(config, debug = true)
        val original = form.key
        form.change("https://A.example:443/new/path")
        assertSame(original, form.key)
        form.change("https://b.example")
        assertNotSame(original, form.key)
        assertEquals("", form.key.text.toString())
        form.change(config.address)
        assertEquals("", form.key.text.toString())
    }

    @Test fun magpiePresetKeepsOnlyASameOriginKeyAndRequiresADebugConnection() {
        val form = ModelAddressField(config, debug = true)
        form.change(WorkBuddyVision.USB_BASE)
        assertEquals("", form.key.text.toString())
        val local = ModelConfig(WorkBuddyVision.USB_BASE, WorkBuddyVision.MODEL, "demo-key")
        assertNull(local.validationError(true))
        assertNotNull(local.validationError(false))
        val same = ModelAddressField(local.copy(address = local.address + "/chat/completions"), debug = true)
        same.change(WorkBuddyVision.USB_BASE)
        assertEquals(local.apiKey, same.key.text.toString())
        assertTrue(WorkBuddyVision.isRedApple("红色苹果。"))
        assertTrue(WorkBuddyVision.isRedApple("苹果红色"))
        for (wrong in listOf("蓝色苹果", "苹果", "红色", "", "不清")) assertFalse(WorkBuddyVision.isRedApple(wrong))
    }

    @Test fun legacyCiphertextLoadsAndTemporaryKeyFailurePreservesIt() {
        assertTrue(store.save(config))
        // Release 0.2.0 did not persist the alias.
        val legacy = disk.prefs.all.filterKeys { it != "alias" }
        disk.prefs.edit().clear().also { e -> legacy.forEach { (k,v) -> e.putString(k, v as String) } }.commit()
        val oldKey = keys.values.toMap()
        keys.failure = KeyStoreException("temporarily unavailable")
        assertFalse(store.save(config.copy(apiKey = "replacement")))
        assertEquals(oldKey, keys.values)
        keys.failure = null
        disk.restart()
        assertEquals(config, store.read())
    }

    @Test fun invalidatedKeyRetiresOnlyAfterReplacementCommits() {
        assertTrue(store.save(config))
        val old = keys.values.keys.single()
        keys.failure = KeyPermanentlyInvalidatedException()
        val replacement = config.copy(address = "https://b.example", apiKey = "test-b")
        disk.failNextCommit = true
        assertFalse(store.save(replacement))
        assertTrue(old in keys.values)
        keys.failure = null
        assertEquals(config, store.read())
        disk.restart()
        assertEquals(config, store.read())
        keys.failure = KeyPermanentlyInvalidatedException()
        assertTrue(store.save(replacement))
        assertFalse(old in keys.values)
        keys.failure = null
        disk.restart()
        assertEquals(replacement, store.read())
    }

    @Test fun clearRestoresDefaultsOnlyAfterDurableRemoval() {
        val defaults = store.read()
        assertTrue(store.save(config))
        disk.failNextCommit = true
        assertFalse(store.clear())
        assertEquals(config, store.read())
        assertTrue(store.clear())
        disk.restart()
        assertTrue(keys.values.isEmpty())
        assertFalse(disk.prefs.contains("ciphertext"))
        assertEquals(defaults, store.read())
    }

    @Test fun recentlySharedFlagIsBoundToThe32RetainedCaptures() {
        val recent = RecentCaptureFeedback()
        val meta = RecentCaptureFeedbackMeta(1L, null, 1f, false, null)
        repeat(1000) { assertNull(recent.selectedForSharing("old-$it")) }
        repeat(33) {
            recent.remember("$it", meta)
            assertNotNull(recent.selectedForSharing("$it"))
            assertNull(recent.selectedForSharing("$it"))
        }
        assertNull(recent.remove("0"))
        assertNotNull(recent.remove("1"))
        recent.remember("0", meta)
        assertNotNull(recent.selectedForSharing("0"))
    }
}
