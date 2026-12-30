package com.app.newspaperss.data

import com.app.newspaperss.edition.EditionBuilder

/** What a test's edition, written with a release note as its error, has in `released`: as a build letting it go writes both. */
fun releasedBy(error: String?): Released? = when (error) {
    EditionBuilder.NOT_SENT -> Released.GAVE_BACK
    EditionBuilder.READ_NOTE -> Released.READ
    EditionBuilder.SKIPPED_NOTE -> Released.SKIPPED
    else -> null
}
