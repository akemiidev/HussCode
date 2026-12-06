package app.ocmobile.api

/** V2 rejects message pages above 200; keep a single source of truth for every paged call. */
object ApiLimits {
    const val MAX_PAGE = 200
    fun clamp(requested: Int) = requested.coerceIn(1, MAX_PAGE)
}
