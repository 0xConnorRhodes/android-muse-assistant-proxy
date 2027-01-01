package com.connor.musevoice.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.X509TrustManager

/**
 * The bundled Mozilla root set (app/src/main/assets/tls/mozilla-roots.pem)
 * parses into a working trust manager and carries the current generation
 * of roots; the API-level gate wires the bundled stack in below API 29
 * and keeps the platform stack above it. The trust-manager cases run on
 * the JVM against the real asset in the source tree (the refresh guard
 * from docs/bundled-tls-roots.md: a stale, empty, or truncated asset
 * fails here).
 */
class TlsTrustManagerTest {

    private val bundle = File("src/main/assets/tls/mozilla-roots.pem")

    private fun bundledCerts(): List<Certificate> =
        // SUN pinned: earlier Robolectric tests can register their own
        // X.509 provider in this shared JVM, and its factory parses the
        // bundle to zero certificates.
        CertificateFactory.getInstance("X.509", "SUN")
            .generateCertificates(bundle.inputStream())
            .toList()

    private fun trustManagerOver(certs: List<Certificate>): X509TrustManager {
        val pem = ByteArrayOutputStream().also { out ->
            val b64 = Base64.getMimeEncoder(64, "\n".toByteArray())
            for (cert in certs) {
                out.write("-----BEGIN CERTIFICATE-----\n".toByteArray())
                out.write(b64.encode(cert.encoded))
                out.write("\n-----END CERTIFICATE-----\n\n".toByteArray())
            }
        }.toByteArray()
        return bundledRootsTrustManager(
            pem.inputStream(), CertificateFactory.getInstance("X.509", "SUN"),
        )
    }

    @Test
    fun bundleIsCurrentAndParses() {
        assertTrue("bundle missing; run scripts/refresh-mozilla-roots.sh", bundle.isFile)
        val certs = bundledCerts()
        assertTrue("bundle looks truncated: ${certs.size} certificates", certs.size > 100)
        val names = certs.filterIsInstance<X509Certificate>()
            .map { it.subjectX500Principal.name }
        // Roots the Android 7-era platform store lacks; refreshes keep
        // them current, so only assert the store shape, not the pins.
        assertTrue(names.any { it.contains("ISRG Root X1") })
        assertTrue(names.any { it.contains("GTS Root R") })
    }

    @Test
    fun trustManagerTrustsOnlyWhatTheBundleContains() {
        val all = bundledCerts()
        val isrg = all.filterIsInstance<X509Certificate>()
            .first { "ISRG Root X1" in it.subjectX500Principal.name }

        // The full bundle anchors its own root.
        trustManagerOver(all).checkServerTrusted(arrayOf(isrg), "RSA")

        // A manager over the bundle minus that root refuses exactly it:
        // the negative case is a subset store (an empty chain makes the
        // JVM trust manager throw IllegalArgumentException, which would
        // test the wrong thing).
        val subset = all.filter {
            it !is X509Certificate || "ISRG Root X1" !in it.subjectX500Principal.name
        }
        try {
            trustManagerOver(subset).checkServerTrusted(arrayOf(isrg), "RSA")
            throw AssertionError("a root outside the store must be refused")
        } catch (_: CertificateException) {
        }
    }
}

/** The Android-level gate on the bundled TLS stack: API 24-28 get the
 *  Conscrypt provider and the bundled roots; API 29 and above get the
 *  platform stack and root store, unchanged (nothing inserted, nothing
 *  wired). Robolectric at each side of the threshold. */
@RunWith(AndroidJUnit4::class)
class TlsGateTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    @Config(sdk = [30])
    fun api30KeepsThePlatformStack() {
        // Security is JVM-global: assert install() adds nothing, rather
        // than that the provider is globally absent (an earlier sandbox
        // may have inserted it).
        val providerBefore = Security.getProvider("Conscrypt") != null
        Tls.install(context)
        assertFalse(Tls.bundledTrustInstalled)
        assertEquals(providerBefore, Security.getProvider("Conscrypt") != null)
    }

    @Test
    @Config(sdk = [24])
    fun api24WiresTheBundledStack() {
        // SUN pinned: earlier Robolectric tests can register their own
        // X.509 provider in this shared JVM, and its factory parses the
        // bundle to zero certificates.
        Tls.install(context, CertificateFactory.getInstance("X.509", "SUN"))
        assertTrue(
            "the bundled roots must be wired in on API 24",
            Tls.bundledTrustInstalled,
        )
    }
}
