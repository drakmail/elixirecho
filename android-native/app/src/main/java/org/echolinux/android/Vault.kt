package org.echolinux.android

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper

// Keep the original 60-byte format readable. New wrappers have a 12-byte
// authenticated header containing a version, lock mode and unique key ID.
// Rewrapping changes only the protection of the random SQLCipher key.
internal class ProfileKeys(private val context: Context, private val file: String) {
    // AtomicFile protects against process death, but two simultaneous
    // readers must not create different keys or retire each other's alias.
    // The app and its notification service run in a single process.
    private companion object {
        val guard = Any()
    }

    private val envelope = AtomicFile(File(context.noBackupFilesDir, "$file.wrap"))
    private val legacy = "org.echolinux.$file.wrap.v1"
    private val prefix = "org.echolinux.$file.wrap.v2."
    private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private inner class Wrapper(val bytes: ByteArray) {
        val offset = bytes.size - 60

        init {
            check(
                offset == 0 ||
                    (offset == 12 &&
                        bytes[0] == 69.toByte() &&
                        bytes[1] == 67.toByte() &&
                        bytes[2] == 2.toByte() &&
                        bytes[3].toInt() in 0..1)
            )
        }

        val locked = offset != 0 && bytes[3].toInt() == 1
        val alias = if (offset == 0) legacy else prefix + bytes.copyOfRange(4, 12).hex()

        fun open(): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = bytes.copyOfRange(offset, offset + 12)
            cipher.init(
                Cipher.DECRYPT_MODE,
                checkNotNull(store.getKey(alias, null)),
                GCMParameterSpec(128, iv),
            )
            if (offset != 0) cipher.updateAAD(bytes, 0, offset)
            return cipher.doFinal(bytes, offset + 12, 48)
        }
    }

    private fun current(): Wrapper? =
        try {
            Wrapper(envelope.readFully())
        } catch (e: FileNotFoundException) {
            // Never offer a new profile over an inaccessible existing database.
            check(!envelope.baseFile.exists() && !context.getDatabasePath(file).exists())
            null
        }

    val locked
        get() = synchronized(guard) { current()?.locked == true }

    fun read(authenticated: Boolean): ByteArray =
        synchronized(guard) {
            val old = current()
            if (old == null) {
                val key = randomBytes(32)
                try {
                    write(key, false)
                } catch (e: Exception) {
                    key.fill(0)
                    throw e
                }
                return@synchronized key
            }
            check(!old.locked || authenticated)
            val key = old.open()
            // Complete cleanup if the process stopped after atomic rename.
            retireOtherKeys(old.alias)
            key
        }

    fun protect(locked: Boolean) =
        synchronized(guard) {
            val old = checkNotNull(current())
            check(old.locked != locked)
            if (locked) check(context.getSystemService(KeyguardManager::class.java).isDeviceSecure)
            val key = old.open()
            try {
                write(key, locked)
            } finally {
                key.fill(0)
            }
        }

    private fun retireOtherKeys(keep: String) {
        val obsolete =
            store
                .aliases()
                .asSequence()
                .filter {
                    it != keep && (it == legacy || it.startsWith(prefix))
                }
                .toList()
        for (alias in obsolete) store.deleteEntry(alias)
    }

    @Suppress("DEPRECATION")
    private fun write(key: ByteArray, locked: Boolean) {
        val suffix = randomBytes(8)
        val alias = prefix + suffix.hex()
        val header = byteArrayOf(69, 67, 2, if (locked) 1 else 0) + suffix
        val spec =
            KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        if (locked) {
            spec.setUserAuthenticationRequired(true)
            // Time-based keys allow the system PIN as well as strong
            // biometrics. The UI separately requires an explicit prompt.
            if (Build.VERSION.SDK_INT >= 30)
                spec.setUserAuthenticationParameters(
                    15,
                    KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG,
                )
            else spec.setUserAuthenticationValidityDurationSeconds(15)
        }
        val wrapping =
            KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(spec.build())
                generateKey()
            }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapping)
        cipher.updateAAD(header)
        val sealed = header + cipher.iv + cipher.doFinal(key)
        // Verify the new key before replacing the only working wrapper.
        val checkKey = Wrapper(sealed).open()
        try {
            check(MessageDigest.isEqual(checkKey, key))
        } finally {
            checkKey.fill(0)
        }
        val output = envelope.startWrite()
        try {
            output.write(sealed)
            output.fd.sync()
            envelope.finishWrite(output)
        } catch (e: Exception) {
            envelope.failWrite(output)
            throw e
        }
        check(envelope.readFully().contentEquals(sealed))
        retireOtherKeys(alias)
    }
}

// SQLCipher's default corruption handler may delete a damaged database.
// Fail closed and leave the original encrypted files available for recovery.
internal class EncryptedHelper(private val password: ByteArray) : SupportSQLiteOpenHelper.Factory {
    override fun create(
        configuration: SupportSQLiteOpenHelper.Configuration
    ): SupportSQLiteOpenHelper {
        val hooks = configuration.callback
        return object :
            SQLiteOpenHelper(
                configuration.context,
                configuration.name,
                password,
                null,
                hooks.version,
                -1,
                DatabaseErrorHandler { _, error -> throw error },
                null,
                false,
            ) {
            override fun onConfigure(db: SQLiteDatabase) = hooks.onConfigure(db)

            override fun onCreate(db: SQLiteDatabase) = hooks.onCreate(db)

            override fun onUpgrade(db: SQLiteDatabase, previous: Int, next: Int) =
                hooks.onUpgrade(db, previous, next)

            override fun onDowngrade(db: SQLiteDatabase, previous: Int, next: Int) =
                hooks.onDowngrade(db, previous, next)

            override fun onOpen(db: SQLiteDatabase) = hooks.onOpen(db)
        }
    }
}

internal class Vault(context: Context, file: String = "echo.db", authenticated: Boolean = false) :
    AutoCloseable {
    private val keys = ProfileKeys(context, file)
    private val key = keys.read(authenticated)
    private val db: EchoDb

    init {
        try {
            System.loadLibrary("sqlcipher")
            db =
                Room.databaseBuilder(context, EchoDb::class.java, file)
                    .openHelperFactory(EncryptedHelper(key))
                    .addMigrations(migrateToRows)
                    .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                    .build()
        } catch (e: Throwable) {
            // The caller gets no vault to close.
            key.fill(0)
            throw e
        }
    }

    private val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val records by lazy { ProfileStore(db, strict = debug) }

    fun read() = records.read()

    fun commit(account: Account) = records.commit(account)

    fun protect(enabled: Boolean) = keys.protect(enabled)

    override fun close() {
        try {
            db.close()
        } finally {
            key.fill(0)
        }
    }
}
