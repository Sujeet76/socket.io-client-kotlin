@file:Suppress("PackageNaming", "PackageName")

package `j$`.time

/**
 * Stands in for the `j$.time.Instant` that core library desugaring puts in an app: the library
 * reads it only through `toString()`, which writes what `java.time.Instant` writes.
 */
class Instant(
    private val epochSecond: Long,
    private val nano: Int,
) {
    override fun toString(): String = java.time.Instant.ofEpochSecond(epochSecond, nano.toLong()).toString()
}
