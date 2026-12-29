package app.aaps.pump.apex.protocol

/** One record of a journal answer: the frame as it came and the record decoded from it. */
class ApexRead<T>(val frame: ApexResponseFrame, val record: T)

/**
 * One answer to a journal read: its records in arrival order, newest first, and the record count
 * the pump declared. A count above the records sent says the answer is the newest part only.
 * [lost]: the places of the answer whose record did not come or could not be read.
 */
class ApexJournalAnswer<T>(val entries: List<ApexRead<T>>, val recordCount: Int, val lost: Int = 0) {

    /** True when as many records came as the pump said it holds: nothing of a whole journal was lost on the way. */
    val cameWhole: Boolean get() = entries.size == recordCount

    /** True when the numbers of the records rise from one to the next. When not, a record came twice or out of its place: the first one may not be the newest. */
    val inOrder: Boolean get() = entries.zipWithNext().all { (above, below) -> above.frame.recordIndex < below.frame.recordIndex }

    /** The records by their number, 0 first, whatever order they came in; of one that came twice, the later. */
    fun byNumber(): ApexJournalAnswer<T> =
        ApexJournalAnswer(entries.associateBy { it.frame.recordIndex }.toSortedMap().values.toList(), recordCount, lost)

    /** The pump said it holds no record: the journal is empty. A state of the pump, not a silence. */
    val empty: Boolean get() = recordCount == 0
}
