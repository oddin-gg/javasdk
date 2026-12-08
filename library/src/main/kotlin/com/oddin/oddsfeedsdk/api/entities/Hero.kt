package com.oddin.oddsfeedsdk.api.entities

/**
 * A Dota 2 hero. A market specifier names a hero only by its [key], for example hero=pudge.
 */
interface Hero {
    val id: Long
    val name: String
    val key: String

    /** Full URL of the hero's icon, or null for a hero without one. */
    val iconPath: String?
}
