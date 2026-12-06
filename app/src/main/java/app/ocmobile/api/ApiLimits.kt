package app.ocmobile.api

/** V2 rejects message pages above 200; keep a single source of truth for every paged call. */
object ApiLimits {
    const val MAX_PAGE = 200
    fun clamp(requested: Int) = requested.coerceIn(1, MAX_PAGE)

    /** Once a cursor exists it carries the order and page size; sending them again is invalid on V2. */
    fun pageQuery(cursor: String?, requested: Int, order: String = "asc"): Map<String, String> =
        if (cursor.isNullOrBlank()) mapOf("limit" to clamp(requested).toString(), "order" to order)
        else mapOf("cursor" to cursor)
}
