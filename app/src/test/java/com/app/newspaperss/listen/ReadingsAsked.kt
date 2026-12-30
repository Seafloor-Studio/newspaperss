package com.app.newspaperss.listen

import com.app.newspaperss.core.listen.ListenScript

// What [Readings] last found, asked by edition as the tests read best: each is what the app asks
// of [Readings.of], or of the book that carries the value.

fun Readings.at(editionId: Long, page: Int): Reading? = of(editionId)?.at(page)
fun Readings.preludeAt(editionId: Long, page: Int): Readings.Prelude? = of(editionId)?.preludeAt(page)
fun Readings.outcomes(editionId: Long): Map<Int, Outcome>? = of(editionId)?.outcomes
fun Readings.passedOver(editionId: Long): Set<Int> = of(editionId)?.passedOver.orEmpty()
fun Readings.leftToRecordings(editionId: Long): Map<Int, LeftToRecording>? = of(editionId)?.leftToRecordings()
fun Readings.passedOverWith(editionId: Long, page: Int): List<Int> = of(editionId)?.passedOverWith(page).orEmpty()
fun Readings.recordings(editionId: Long): List<Reading>? = of(editionId)?.recordings()
fun Readings.ending(editionId: Long): List<EndEpisode> = of(editionId)?.ending.orEmpty()
suspend fun Readings.spokenAround(editionId: Long, script: suspend (page: Int) -> ListenScript?): List<String> =
    of(editionId)?.spokenAround(script).orEmpty()
