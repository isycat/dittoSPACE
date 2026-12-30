package space.ditto.server.core

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Collections for data that several requests use at once.
 *
 * Requests run in parallel on real threads. Kotlin's own mutable collections are not safe there: two
 * writers can damage a map so that a later call on it never returns. Every operation here holds a
 * short internal lock, and everything that hands out more than one element hands out a copy. These
 * types deliberately do not implement MutableMap/MutableSet/MutableList, whose live views would let
 * a caller step around the lock.
 */
class SharedMap<K, V> {
    private val lock = SynchronizedObject()
    private val map = LinkedHashMap<K, V>()

    val size: Int get() = synchronized(lock) { map.size }
    val keys: Set<K> get() = synchronized(lock) { LinkedHashSet(map.keys) }
    val values: List<V> get() = synchronized(lock) { ArrayList(map.values) }
    val entries: List<Pair<K, V>> get() = synchronized(lock) { map.map { it.key to it.value } }

    operator fun get(key: K): V? = synchronized(lock) { map[key] }

    operator fun set(key: K, value: V) {
        synchronized(lock) { map[key] = value }
    }

    operator fun contains(key: K): Boolean = synchronized(lock) { map.containsKey(key) }

    fun remove(key: K): V? = synchronized(lock) { map.remove(key) }

    /** Stores [value] unless [key] is present, and returns the value that is stored afterwards. */
    fun putIfAbsent(key: K, value: V): V = synchronized(lock) {
        if (map.containsKey(key)) map.getValue(key) else value.also { map[key] = it }
    }

    /** Replaces the value of [key] in one step. [change] must be quick; returning null removes the key. */
    fun update(key: K, change: (V?) -> V?): V? = synchronized(lock) {
        val next = change(map[key])
        if (next == null) map.remove(key) else map[key] = next
        next
    }

    fun removeIf(predicate: (K, V) -> Boolean) {
        synchronized(lock) { map.entries.removeAll { predicate(it.key, it.value) } }
    }

    fun replaceAll(content: Map<K, V>) {
        synchronized(lock) {
            map.clear()
            map.putAll(content)
        }
    }

    fun clear() {
        synchronized(lock) { map.clear() }
    }

    fun toMap(): Map<K, V> = synchronized(lock) { LinkedHashMap(map) }
}

/** See [SharedMap]. */
class SharedSet<T> {
    private val lock = SynchronizedObject()
    private val set = LinkedHashSet<T>()

    operator fun contains(element: T): Boolean = synchronized(lock) { element in set }

    operator fun plusAssign(element: T) {
        synchronized(lock) { set.add(element) }
    }

    fun remove(element: T): Boolean = synchronized(lock) { set.remove(element) }

    fun removeIf(predicate: (T) -> Boolean) {
        synchronized(lock) { set.removeAll { predicate(it) } }
    }

    fun clear() {
        synchronized(lock) { set.clear() }
    }

    fun isEmpty(): Boolean = synchronized(lock) { set.isEmpty() }

    fun toSet(): Set<T> = synchronized(lock) { LinkedHashSet(set) }
}

/** See [SharedMap]. Iterates over a copy. */
class SharedList<T>(initial: Collection<T> = emptyList()) : Iterable<T> {
    private val lock = SynchronizedObject()
    private val list = ArrayList(initial)

    val size: Int get() = synchronized(lock) { list.size }

    operator fun plusAssign(element: T) {
        synchronized(lock) { list.add(element) }
    }

    /** Appends [element] and drops the oldest elements beyond [max]. */
    fun addBounded(element: T, max: Int) {
        synchronized(lock) {
            list.add(element)
            while (list.size > max) list.removeAt(0)
        }
    }

    /** Replaces the first element matching [predicate] in one step, and returns the replacement. */
    fun updateFirst(predicate: (T) -> Boolean, change: (T) -> T): T? = synchronized(lock) {
        val idx = list.indexOfFirst(predicate)
        if (idx < 0) null else change(list[idx]).also { list[idx] = it }
    }

    fun toList(): List<T> = synchronized(lock) { ArrayList(list) }

    override fun iterator(): Iterator<T> = toList().iterator()
}

/**
 * One [Mutex] per key, for read-change-write steps that call out to a store: two changes to the same
 * channel or item run one after the other, and changes to different ones do not wait for each other.
 * Not reentrant. A key's mutex exists only while someone holds or waits for it.
 */
class KeyedMutex<K> {
    private class Entry {
        val mutex = Mutex()
        var users = 0
    }

    private val lock = SynchronizedObject()
    private val entries = HashMap<K, Entry>()

    suspend fun <T> withLock(key: K, action: suspend () -> T): T {
        val entry = synchronized(lock) { entries.getOrPut(key) { Entry() }.also { it.users++ } }
        try {
            return entry.mutex.withLock { action() }
        } finally {
            synchronized(lock) { if (--entry.users == 0) entries.remove(key) }
        }
    }
}
