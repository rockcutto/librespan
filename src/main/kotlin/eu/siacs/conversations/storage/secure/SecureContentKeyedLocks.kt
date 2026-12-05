// SPDX-License-Identifier: MPL-2.0
package eu.siacs.conversations.storage.secure

import java.util.concurrent.locks.ReentrantLock

/** Entries live only while a caller holds or is queued for the corresponding lock. */
internal class SecureContentKeyedLocks<K> {
    private class Entry {
        val lock = ReentrantLock()
        var users = 0
    }

    private val entries = HashMap<K, Entry>()

    fun acquire(key: K): AutoCloseable {
        val entry = synchronized(entries) {
            entries.getOrPut(key, ::Entry).also { it.users++ }
        }
        entry.lock.lock()
        return AutoCloseable {
            entry.lock.unlock()
            synchronized(entries) {
                if (--entry.users == 0) entries.remove(key)
            }
        }
    }
}
