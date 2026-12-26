package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.model.KeyAlgorithm
import com.toxicbakery.app.bison.ssh.SshPublicKeyProvider

/**
 * An [SshPublicKeyProvider] for tests that keeps its keys in memory. A key is only its `authorized_keys` line. The
 * line is test data and not a real key.
 *
 * [onMake] runs before the provider makes a key, so that a test can make the creation fail or wait.
 */
internal class FakeKeyProvider(
    private val onMake: suspend (keyAlias: String) -> Unit = {},
) : SshPublicKeyProvider {

    /** The stored lines, by key alias. A test can put a line here to give the device a key. */
    val keys = mutableMapOf<String, String>()

    /** One entry for each key that [authorizedKeyLine] made: the alias, the key type, and the biometric setting. */
    val made = mutableListOf<Triple<String, KeyAlgorithm, Boolean>>()

    /** The aliases that [existingAuthorizedKeyLine] got, in sequence. */
    val reads = mutableListOf<String>()

    /** When it is not null, [existingAuthorizedKeyLine] throws it. */
    var readError: Exception? = null

    override suspend fun existingAuthorizedKeyLine(keyAlias: String, algorithm: KeyAlgorithm): String? {
        reads += keyAlias
        readError?.let { throw it }
        return keys[keyAlias]
    }

    override suspend fun authorizedKeyLine(keyAlias: String, algorithm: KeyAlgorithm, requireBiometric: Boolean): String {
        keys[keyAlias]?.let { return it }
        onMake(keyAlias)
        made += Triple(keyAlias, algorithm, requireBiometric)
        return lineOf(keyAlias, algorithm).also { keys[keyAlias] = it }
    }

    override suspend fun regenerateAuthorizedKeyLine(
        keyAlias: String,
        algorithm: KeyAlgorithm,
        requireBiometric: Boolean,
    ): String = "${lineOf(keyAlias, algorithm)} new".also { keys[keyAlias] = it }

    companion object {
        /** Returns the line that this provider makes for [keyAlias]. */
        fun lineOf(keyAlias: String, algorithm: KeyAlgorithm): String = "${algorithm.sshKeyType} AAAA$keyAlias bisonherdr"
    }
}
