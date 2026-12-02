package sa.nitasi.migrate

import sa.nitasi.core.ScratchTenantDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom

/**
 * The tenants' Zitadel instances in the tests: made by the real command, in the Zitadel of the
 * developer machine or the pipeline (compose.yaml), with the settings that `-Plocal` or the pipeline
 * gives. Each cell keeps its tenants' keys in a folder of its own, and removes its instances when it
 * is removed. Every name is made up.
 */
internal object TestSignIn {

    /**
     * A label of this run. Zitadel keeps each domain once across all its instances, so the
     * sign-in addresses of one run must never meet those of another, nor of a run that stopped
     * before it could remove its instances.
     */
    val run: String = SecureRandom().let { random -> (1..6).map { "abcdefghijklmnopqrstuvwxyz0123456789"[random.nextInt(36)] }.joinToString("") }

    /** The domain of the tenants of the cell [cell] in this run, such as `two-k3x9qz.nitasi.test`. `.test` never leads anywhere. */
    fun baseDomain(cell: String) = "$cell-$run.nitasi.test"

    /** The first administrator of every synthetic tenant, at a reserved domain that no mail reaches. */
    val admin = FirstAdmin("admin@synthetic.example", "Synthetic", "Administrator")

    /** The settings of the machine or the pipeline, with the keys in [keys]. */
    fun settings(keys: Path = Files.createTempDirectory("nitasi-sign-in-keys")): SignInSettings =
        SignInSettings.from { name -> if (name == SignInSettings.KEYS_DIRECTORY) keys.toString() else System.getenv(name) }

    fun instances(keys: Path = Files.createTempDirectory("nitasi-sign-in-keys")): SignInInstances = SignInInstances(settings(keys))

    /** Removes the instance of every tenant that [catalogue] lists, and their keys. */
    fun removeInstances(catalogue: ScratchTenantDatabase, instances: SignInInstances) {
        catalogue.asOwner { jdbc ->
            jdbc.query("select sign_in_instance_id, sign_in_key_name from tenant where sign_in_instance_id is not null", { row, _ -> row.getString(1) to row.getString(2) })
        }.forEach { (instance, key) ->
            instances.removeKey(key)
            instances.remove(instance)
        }
    }
}

/** The core's application key comes from Zitadel in PKCS#1 form; Java reads PKCS#8, which wraps it with the name of RSA. */
internal object Pkcs1 {
    private val rsaAlgorithm = byteArrayOf(0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00)

    fun toPkcs8(pkcs1: ByteArray): ByteArray {
        val body = byteArrayOf(0x02, 0x01, 0x00) + rsaAlgorithm + der(0x04, pkcs1)
        return der(0x30, body)
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = content.size
        val encodedLength = when {
            length < 0x80 -> byteArrayOf(length.toByte())
            length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
            length < 0x10000 -> byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
            else -> byteArrayOf(0x83.toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte())
        }
        return byteArrayOf(tag.toByte()) + encodedLength + content
    }
}
